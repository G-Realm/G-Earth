package gearth.app.services.packet_info;

import gearth.app.services.packet_info.providers.RemotePacketInfoProvider;
import gearth.app.services.packet_info.providers.implementations.GEarthUnityPacketInfoProvider;
import gearth.app.services.packet_info.providers.implementations.SulekPacketInfoProvider;
import gearth.protocol.connection.HClient;
import gearth.services.packet_info.PacketInfo;
import gearth.services.packet_info.PacketInfoManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;

public class PacketInfoManagerRemote {

    private static final Logger LOG = LoggerFactory.getLogger(PacketInfoManagerRemote.class);

    public static PacketInfoManager fromHotelVersion(String hotelVersion, HClient clientType) {
        final AtomicReference<String> version = new AtomicReference<>(hotelVersion);
        final List<PacketInfo> result = new ArrayList<>();

        if (clientType == HClient.UNITY) {
            result.addAll(new GEarthUnityPacketInfoProvider(hotelVersion).provide());
        } else if (shouldFetchFromSulek(clientType, hotelVersion)) {
            try {
                List<RemotePacketInfoProvider> providers = new ArrayList<>();
                providers.add(new SulekPacketInfoProvider(clientType, hotelVersion));

                Semaphore blockUntilComplete = new Semaphore(providers.size());
                blockUntilComplete.acquire(providers.size());

                List<PacketInfo> synchronizedResult = Collections.synchronizedList(result);

                for (RemotePacketInfoProvider provider : providers) {
                    new Thread(() -> {
                        try {
                            final List<PacketInfo> packets = provider.provide();

                            if (!packets.isEmpty()) {
                                synchronizedResult.addAll(packets);
                                version.set(provider.getHotelVersion());
                            }
                        } catch (Throwable t) {
                            LOG.error("Packet info provider {} failed", provider.getClass().getSimpleName(), t);
                        } finally {
                            // Unblock the waiting thread even if a provider fails.
                            blockUntilComplete.release();
                        }
                    }).start();
                }

                blockUntilComplete.acquire(providers.size());
            } catch (InterruptedException e) {
                LOG.error("Error while waiting for packet info providers to finish", e);
            }
        }

        return new PacketInfoManager(version.get(), result);
    }

    private static boolean shouldFetchFromSulek(HClient clientType, String hotelVersion) {
        if (clientType == HClient.HTML5) {
            return !hotelVersion.isBlank();
        }

        return clientType == HClient.FLASH
                || clientType == HClient.NITRO
                || clientType == HClient.SHOCKWAVE;
    }
}
