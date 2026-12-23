package gearth.app.protocol.connection.proxy.nitro;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public class NitroPacketEvent {

    /**
     * The raw packet buffer.
     * This can be a fragment of the full packet.
     */
    public byte[] buffer;

    /**
     * If true, the packet will bypass the G-Earth packet handler and will be sent directly to the client/server.
     * If false, the packet will be processed by the G-Earth packet handler as normal.
     * <p>
     * This only applies to packets coming into G-Earth.
     */
    public boolean bypass;

    /**
     * If true, the packet will be dropped.
     */
    public boolean cancel;

    /**
     * Buffers to send as separate transport writes immediately after {@link #buffer}.
     * This only applies to packets going out of G-Earth and is ignored when the event is cancelled.
     */
    private final List<byte[]> followUpBuffers = new ArrayList<>();

    public NitroPacketEvent(byte[] buffer) {
        this.buffer = buffer;
    }

    public void addFollowUpBuffer(final byte[] buffer) {
        followUpBuffers.add(Objects.requireNonNull(buffer, "buffer"));
    }

    public List<byte[]> getFollowUpBuffers() {
        return followUpBuffers;
    }
}
