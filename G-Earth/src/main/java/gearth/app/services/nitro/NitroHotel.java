package gearth.app.services.nitro;

import gearth.app.protocol.connection.proxy.nitro.NitroConstants;
import gearth.services.packet_info.PacketInfoManager;

import java.util.List;

public abstract class NitroHotel {

    private final String name;
    private final List<String> websocketUrls;
    private final List<NitroAsset> assetWhitelist;

    public NitroHotel(final String name, final List<String> websocketUrls, final List<NitroAsset> assetWhitelist) {
        this.name = name;
        this.websocketUrls = websocketUrls;
        this.assetWhitelist = assetWhitelist;
    }

    public String getName() {
        return name;
    }

    public boolean skipWebsocket(final String websocketUrl) {
        return false;
    }

    public boolean hasWebsocket(final String websocketUrl) {
        for (final String url : websocketUrls) {
            if (url.endsWith("*")) {
                final String prefix = url.substring(0, url.length() - 1);

                if (websocketUrl.startsWith(prefix)) {
                    return true;
                }
            } else if (websocketUrl.equals(url)) {
                return true;
            }
        }

        return false;
    }

    public boolean hasAsset(final String host, final String uri) {
        return assetWhitelist.stream().anyMatch(asset -> asset.matches(host, uri));
    }

    public byte[] checkAsset(final String host, final String uri, final byte[] data) {
        if (!hasAsset(host, uri)) {
            return data;
        }

        loadAsset(host, uri, data);
        return modifyAsset(host, uri, data);
    }

    public boolean isInitialFrame(final String websocketUrl, final byte[] data) {
        return true;
    }

    /**
     * Resolve the release before the first frame reaches the packet handler.
     * Hotels that share Nitro's packet definitions use the default revision.
     */
    public String getRelease(final byte[] initialFrame) {
        return NitroConstants.WEBSOCKET_REVISION;
    }

    /**
     * Create a modifier with the packet metadata owned by this connection's proxy.
     *
     * <p>The default implementation preserves existing hotel implementations that do not need
     * packet metadata.</p>
     *
     * @param websocketUrl The normalized WebSocket URL.
     * @param packetInfoManager The same packet info manager used by the proxy.
     * @return The hotel's modifier, or null to use the default packet handler.
     */
    public abstract NitroPacketModifier createPacketModifier(final String websocketUrl, final PacketInfoManager packetInfoManager);

    /**
     * Proxy loaded an asset for this hotel.
     *
     * @param host The host.
     * @param uri The uri path.
     * @param data The data of the asset.
     */
    protected void loadAsset(final String host, final String uri, final byte[] data) {
    }

    /**
     * Return new bytes to replace a matched asset, or the original array to leave it unchanged.
     */
    protected byte[] modifyAsset(final String host, final String uri, final byte[] data) {
        return data;
    }
}
