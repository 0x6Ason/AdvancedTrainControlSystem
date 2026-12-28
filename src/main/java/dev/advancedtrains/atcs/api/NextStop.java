package dev.advancedtrains.atcs.api;

import org.jspecify.annotations.Nullable;

/**
 * Where a train calls next.
 *
 * @param stationId  the station's id as in network.yml
 * @param platformId the platform or track it is to use there, or null when its service names none. A train whose stop
 *                   names several tracks has been given this one and keeps it until it has called there.
 */
public record NextStop(String stationId, @Nullable String platformId) {
}
