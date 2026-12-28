package dev.advancedtrains.atcs.network;

import java.util.Objects;

/** Identifies one platform of one station. */
public record PlatformRef(String stationId, String platformId) {

    public PlatformRef {
        Objects.requireNonNull(stationId, "stationId");
        Objects.requireNonNull(platformId, "platformId");
    }

    /** Reads {@code station:platform}, as {@link #toString} writes it. */
    public static PlatformRef parse(String text) {
        int colon = text.indexOf(':');
        if (colon <= 0 || colon == text.length() - 1) {
            throw new IllegalArgumentException("Expected station:platform but found '" + text + "'");
        }
        return new PlatformRef(text.substring(0, colon), text.substring(colon + 1));
    }

    @Override
    public String toString() {
        return stationId + ":" + platformId;
    }
}
