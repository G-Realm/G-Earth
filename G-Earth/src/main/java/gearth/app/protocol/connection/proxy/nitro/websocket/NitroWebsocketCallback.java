package gearth.app.protocol.connection.proxy.nitro.websocket;

import gearth.app.services.nitro.NitroHotel;
import io.netty.channel.Channel;

public interface NitroWebsocketCallback {

    void onConnected(NitroHotel hotel, String websocketUrl, String release, Channel client, Channel server);

    void onHandshakeComplete();

    void onClose();

    void onClientMessage(final byte[] buffer);

    void onServerMessage(final byte[] buffer);

}
