package gearth.app.services.nitro;

import gearth.app.services.nitro.hotels.ConfiguredNitroHotel;
import gearth.app.services.nitro.hotels.Habbo;
import gearth.app.services.nitro.hotels.HabboCity;
import gearth.app.services.nitro.hotels.HabboSK;
import gearth.app.services.nitro.hotels.HubbeBiz;
import gearth.app.services.nitro.hotels.HubbeSt;
import gearth.app.services.nitro.hotels.Leet;
import gearth.protocol.connection.HClient;

import java.util.ArrayList;
import java.util.List;

public class NitroHotelManager {

    private final HClient clientType;
    private final List<NitroHotel> hotels;
    private final NitroHotel defaultHotel;

    public NitroHotelManager() {
        this(HClient.NITRO);
    }

    public NitroHotelManager(final HClient clientType) {
        this.clientType = clientType;

        if (clientType == HClient.HTML5) {
            this.defaultHotel = new Habbo();
            this.hotels = List.of(this.defaultHotel);
            return;
        }

        this.defaultHotel = null;
        this.hotels = new ArrayList<>(ConfiguredNitroHotel.load());
        this.hotels.add(new HabboCity());
        this.hotels.add(new HabboSK());
        this.hotels.add(new HubbeSt());
        this.hotels.add(new HubbeBiz());
        this.hotels.add(new Leet());
    }

    public HClient getClientType() {
        return clientType;
    }

    /**
     * Used when the client hello identifies a game connection without a configured URL.
     * HTML5 uses Habbo here. Nitro uses its default packet handler.
     */
    public NitroHotel getDefaultHotel() {
        return defaultHotel;
    }

    public boolean hasAsset(final String host, final String uri) {
        return hotels.stream().anyMatch(hotel -> hotel.hasAsset(host, uri));
    }

    public byte[] checkAsset(final String host, final String uri, final byte[] data) {
        byte[] content = data;

        for (final NitroHotel hotel : hotels) {
            content = hotel.checkAsset(host, uri, content);
        }

        return content;
    }

    public NitroHotel getByWebsocketOrNull(final String websocketUrl) {
        for (final NitroHotel hotel : hotels) {
            if (hotel.hasWebsocket(websocketUrl)) {
                return hotel;
            }
        }

        return null;
    }

    public static String normalizeWebsocketUrl(final String websocketUrl) {
        final int queryStart = websocketUrl.indexOf('?');

        if (queryStart == -1) {
            return websocketUrl;
        }

        return websocketUrl.substring(0, queryStart);
    }
}
