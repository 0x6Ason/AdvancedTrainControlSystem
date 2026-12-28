package dev.advancedtrains.atcs.api;

import java.util.Optional;

/**
 * Where trains are going, for other plugins that share track with ATCS trains (a junction that sets its own rails, a
 * display). Obtain it from Bukkit's services manager:
 *
 * <pre>
 * TrainApi trains = Bukkit.getServicesManager().load(TrainApi.class);
 * trains.nextStop(train.getProperties().getTrainName()).ifPresent(stop -> sendTo(stop.stationId(), stop.platformId()));
 * </pre>
 *
 * Use it on the server's main thread only.
 */
public interface TrainApi {

    /**
     * The stop a loaded train calls at next on its service.
     *
     * @param trainName the TrainCarts name of the train
     * @return empty when the train is not loaded, runs on no service, is on its way to the depot or has ended its trip
     */
    Optional<NextStop> nextStop(String trainName);
}
