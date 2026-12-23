package gearth.app.services.nitro.hotels;

import gearth.app.protocol.connection.proxy.nitro.NitroConstants;
import gearth.app.protocol.connection.proxy.nitro.NitroPacketEvent;
import gearth.app.protocol.crypto.HabboDiffieHellman;
import gearth.app.protocol.crypto.HabboRC4;
import gearth.app.protocol.crypto.HabboRSACrypto;
import gearth.app.services.nitro.NitroHotel;
import gearth.app.services.nitro.NitroPacketModifier;
import gearth.protocol.HMessage;
import gearth.protocol.HPacket;
import gearth.protocol.HPacketFormat;
import gearth.services.packet_info.PacketInfo;
import gearth.services.packet_info.PacketInfoManager;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Habbo extends NitroHotel {

    private static final String LAUNCHER_HOST = "images.habbo.com";
    private static final String LAUNCHER_PATH_SUFFIX = "/HabboAirLauncher.browser.js";

    private static final int MAX_RELEASE_LENGTH = 128;
    private static final Pattern RELEASE_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    private static final Pattern CRYPTO_MODULUS_PATTERN = Pattern.compile("\"([0-9A-F]+)\",\"(10001)\"");

    private static final String MY_EXPONENT = "3";
    private static final String MY_MODULUS = "86851dd364d5c5cece3c883171cc6ddc5760779b992482bd1e20dd296888df91b33b936a7b93f06d29e8870f703a216257dec7c81de0058fea4cc5116f75e6efc4e9113513e45357dc3fd43d4efab5963ef178b78bd61e81a14c603b24c8bcce0a12230b320045498edc29282ff0603bc7b7dae8fc1b05b52b2f301a9dc783b7";
    private static final String MY_PRIVATE_EXPONENT = "59ae13e243392e89ded305764bdd9e92e4eafa67bb6dac7e1415e8c645b0950bccd26246fd0d4af37145af5fa026c0ec3a94853013eaae5ff1888360f4f9449ee023762ec195dff3f30ca0b08b8c947e3859877b5d7dced5c8715c58b53740b84e11fbc71349a27c31745fcefeeea57cff291099205e230e0c7c27e8e1c0512b";

    private String cryptoExponent;
    private String cryptoModulus;

    public Habbo() {
        super("Habbo", List.of(), List.of());
    }

    @Override
    public boolean hasAsset(final String host, final String uri) {
        return LAUNCHER_HOST.equalsIgnoreCase(host) && uri.endsWith(LAUNCHER_PATH_SUFFIX);
    }

    @Override
    protected byte[] modifyAsset(final String host, final String uri, final byte[] data) {
        final String source = new String(data, StandardCharsets.UTF_8);
        final String modified = modifyLauncher(source);

        if (source.equals(modified)) {
            return data;
        }

        return modified.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Apply HTML5-specific changes to HabboAirLauncher.browser.js here.
     */
    protected String modifyLauncher(String source) {
        final Matcher modulus = CRYPTO_MODULUS_PATTERN.matcher(source);

        if (modulus.find()) {
            cryptoExponent = modulus.group(2);
            cryptoModulus = modulus.group(1);

            source = source.replace(modulus.group(0), "\"" + MY_MODULUS + "\",\"" + MY_EXPONENT + "\"");
        }

        return source;
    }

    @Override
    public String getRelease(final byte[] initialFrame) {
        // The first field of the client hello is a length-prefixed release string.
        final HPacket clientHello = new HPacket(initialFrame);
        final int lengthOffset = clientHello.getReadIndex();
        final int availableBytes = clientHello.getBytesLength() - lengthOffset - Short.BYTES;

        if (availableBytes < 1) {
            return "";
        }

        final int releaseLength = clientHello.readUshort(lengthOffset);

        if (releaseLength == 0 || releaseLength > availableBytes || releaseLength > MAX_RELEASE_LENGTH) {
            return "";
        }

        // The release becomes part of both the Sulek URL and the local cache filename.
        final String release = clientHello.readString();

        if (!RELEASE_PATTERN.matcher(release).matches()) {
            return "";
        }

        return release;
    }

    @Override
    public NitroPacketModifier createPacketModifier(final String websocketUrl, final PacketInfoManager packetInfoManager) {
        if (cryptoExponent == null || cryptoModulus == null) {
            throw new IllegalStateException("Crypto exponent and modulus must be set before creating a packet modifier.");
        }

        return new HabboPacketModifier(cryptoExponent, cryptoModulus, packetInfoManager);
    }

    public static class HabboPacketModifier implements NitroPacketModifier {

        private static final String INIT_DIFFIE_HANDSHAKE = "InitDiffieHandshake";
        private static final String COMPLETE_DIFFIE_HANDSHAKE = "CompleteDiffieHandshake";
        private static final int MAX_CLEAR_HANDSHAKE_BUFFER = NitroConstants.WEBSOCKET_BUFFER_SIZE;
        private static final int MAX_PENDING_CLIENT_PACKETS = 4096;

        private final PacketInfoManager packetInfoManager;

        private final HabboDiffieHellman withClient;
        private final HabboDiffieHellman withServer;

        private volatile byte[] clientSharedKey;

        private volatile HabboRC4 clientDecrypt;
        private volatile HabboRC4 clientEncrypt;
        private volatile HabboRC4 serverDecrypt;
        private volatile HabboRC4 serverEncrypt;

        private volatile boolean serverParametersReceived;
        private volatile boolean serverHandshakeComplete;
        private volatile boolean clientHandshakePending;
        private volatile boolean clientHandshakeComplete;
        private volatile boolean serverClientEncryption;

        private byte[] pendingServerCleartext = new byte[0];
        private final List<byte[]> pendingClientPackets = new ArrayList<>();
        private int pendingClientBytes;

        public HabboPacketModifier(final String serverExponent,
                                   final String serverModulus,
                                   final PacketInfoManager packetInfoManager) {
            this.withClient = new HabboDiffieHellman(
                    new HabboRSACrypto(MY_EXPONENT, MY_MODULUS, MY_PRIVATE_EXPONENT),
                    HabboDiffieHellman.Role.SERVER
            );
            this.withServer = new HabboDiffieHellman(
                    new HabboRSACrypto(serverExponent, serverModulus),
                    HabboDiffieHellman.Role.CLIENT
            );
            this.packetInfoManager = Objects.requireNonNull(packetInfoManager, "packetInfoManager");
        }

        private boolean isPacket(final HPacket packet, final HMessage.Direction direction, final String name) {
            final PacketInfo packetInfo = packetInfoManager.getPacketInfoFromName(direction, name);
            return packetInfo != null && packetInfo.getHeaderId() == packet.headerId();
        }

        private static void applyCipher(final HabboRC4 cipher, final NitroPacketEvent event,
                                        final boolean cloneBuffer) {
            if (cloneBuffer) {
                event.buffer = event.buffer.clone();
            }

            synchronized (cipher) {
                cipher.parse(event.buffer);
            }
        }

        private static void requireState(final boolean condition, final String message) {
            if (!condition) {
                throw new IllegalStateException(message);
            }
        }

        private static int clearPacketLength(final byte[] buffer, final int offset) {
            final int payloadLength = ByteBuffer.wrap(buffer, offset, Integer.BYTES).getInt();
            requireState(payloadLength >= Short.BYTES, "Server sent an invalid EvaWire packet length.");

            final long packetLength = Integer.BYTES + (long) payloadLength;
            requireState(packetLength <= MAX_CLEAR_HANDSHAKE_BUFFER,
                    "Server sent an oversized EvaWire packet.");

            return (int) packetLength;
        }

        private synchronized void activateClientEncryption() {
            if (clientHandshakeComplete) {
                return;
            }

            requireState(clientSharedKey != null, "Client shared key has not been negotiated.");

            clientDecrypt = new HabboRC4(clientSharedKey);
            clientEncrypt = serverClientEncryption ? new HabboRC4(clientSharedKey) : null;
            clientSharedKey = null;
            clientHandshakePending = false;
            clientHandshakeComplete = true;
        }

        private void deferClientPacket(final NitroPacketEvent event) {
            final long deferredBytes = (long) pendingClientBytes + event.buffer.length;
            requireState(deferredBytes <= MAX_CLEAR_HANDSHAKE_BUFFER,
                    "Client-bound handshake queue exceeded the maximum size.");
            requireState(pendingClientPackets.size() < MAX_PENDING_CLIENT_PACKETS,
                    "Client-bound handshake queue exceeded the maximum packet count.");

            pendingClientPackets.add(event.buffer.clone());
            pendingClientBytes = (int) deferredBytes;
            event.cancel = true;
        }

        private void attachDeferredClientPackets(final NitroPacketEvent event) {
            if (pendingClientPackets.isEmpty()) {
                return;
            }

            final HabboRC4 cipher = clientEncrypt;

            for (final byte[] packet : pendingClientPackets) {
                if (cipher != null) {
                    cipher.parse(packet);
                }

                // CompleteDiffieHandshake must occupy its own clear WebSocket frame. The browser
                // enables RC4 only before it receives these subsequent frames.
                event.addFollowUpBuffer(packet);
            }

            pendingClientPackets.clear();
            pendingClientBytes = 0;
        }

        @Override
        public void clientToGearth(final NitroPacketEvent event) {
            final HabboRC4 cipher = clientDecrypt;

            if (cipher != null) {
                applyCipher(cipher, event, false);
            }
        }

        @Override
        public synchronized void gearthToClient(final NitroPacketEvent event) {
            if (clientHandshakePending) {
                final HPacket packet = HPacketFormat.EVA_WIRE.createPacket(event.buffer);

                if (isPacket(packet, HMessage.Direction.TOCLIENT, COMPLETE_DIFFIE_HANDSHAKE)) {
                    // The CompleteDiffieHandshake response itself is plaintext. The browser starts
                    // using RC4 only after receiving it.
                    activateClientEncryption();
                    attachDeferredClientPackets(event);
                    event.cancel = false;
                    return;
                }

                // Extension interception can finish later packets before the handshake response.
                // Hold them so the browser always sees CompleteDiffieHandshake first.
                deferClientPacket(event);
                return;
            }

            if (!clientHandshakeComplete) {
                return;
            }

            final HabboRC4 cipher = clientEncrypt;

            if (cipher != null) {
                // TOCLIENT buffers may still be referenced by the logger/extension pipeline.
                applyCipher(cipher, event, true);
            }
        }

        private byte[] modifyServerHandshakePacket(final byte[] buffer) throws Exception {
            final HPacket packet = HPacketFormat.EVA_WIRE.createPacket(buffer);

            if (isPacket(packet, HMessage.Direction.TOCLIENT, INIT_DIFFIE_HANDSHAKE)) {
                requireState(!serverParametersReceived, "Server sent Diffie-Hellman parameters twice.");

                final String signedPrime = packet.readString();
                final String signedGenerator = packet.readString();

                this.withServer.doHandshake(signedPrime, signedGenerator);
                this.serverParametersReceived = true;

                final HPacket packetToSend = HPacketFormat.EVA_WIRE.createPacket(packet.headerId());

                packetToSend.appendString(this.withClient.getSignedPrime());
                packetToSend.appendString(this.withClient.getSignedGenerator());

                return packetToSend.toBytes();
            }

            if (isPacket(packet, HMessage.Direction.TOCLIENT, COMPLETE_DIFFIE_HANDSHAKE)) {
                requireState(serverParametersReceived, "Server completed Diffie-Hellman before initialization.");
                requireState(clientSharedKey != null, "Server completed Diffie-Hellman before the client.");

                final String signedPublicKey = packet.readString();
                final boolean hasEncryptionFlag = packet.isEOF() == 0;
                final boolean enableServerClientEncryption = hasEncryptionFlag && packet.readBoolean();
                final byte[] serverSharedKey = this.withServer.getSharedKey(signedPublicKey);

                final HPacket packetToSend = HPacketFormat.EVA_WIRE.createPacket(packet.headerId());
                packetToSend.appendString(this.withClient.getPublicKey());

                if (hasEncryptionFlag) {
                    packetToSend.appendBoolean(enableServerClientEncryption);
                }

                // The response above is still plaintext. Only subsequent server frames use RC4.
                this.serverEncrypt = new HabboRC4(serverSharedKey);
                this.serverDecrypt = enableServerClientEncryption ? new HabboRC4(serverSharedKey) : null;
                this.serverClientEncryption = enableServerClientEncryption;
                this.clientHandshakePending = true;
                this.serverHandshakeComplete = true;

                return packetToSend.toBytes();
            }

            return buffer;
        }

        @Override
        public synchronized void serverToGearth(final NitroPacketEvent event) throws Exception {
            if (serverHandshakeComplete) {
                final HabboRC4 cipher = serverDecrypt;

                if (cipher != null) {
                    applyCipher(cipher, event, false);
                }
                return;
            }

            if (pendingServerCleartext.length == 0 && event.buffer.length >= Integer.BYTES) {
                final int packetLength = clearPacketLength(event.buffer, 0);

                if (packetLength == event.buffer.length) {
                    event.buffer = modifyServerHandshakePacket(event.buffer);
                    return;
                }
            }

            final long bufferedLength = (long) pendingServerCleartext.length + event.buffer.length;
            requireState(bufferedLength <= MAX_CLEAR_HANDSHAKE_BUFFER,
                    "Server clear-text handshake buffer exceeded the maximum size.");

            final byte[] buffered = new byte[(int) bufferedLength];
            System.arraycopy(pendingServerCleartext, 0, buffered, 0, pendingServerCleartext.length);
            System.arraycopy(event.buffer, 0, buffered, pendingServerCleartext.length, event.buffer.length);
            pendingServerCleartext = new byte[0];

            final ByteArrayOutputStream output = new ByteArrayOutputStream(buffered.length);
            int offset = 0;

            while (!serverHandshakeComplete) {
                if (buffered.length - offset < Integer.BYTES) {
                    pendingServerCleartext = Arrays.copyOfRange(buffered, offset, buffered.length);
                    break;
                }

                final int packetLength = clearPacketLength(buffered, offset);

                if (buffered.length - offset < packetLength) {
                    pendingServerCleartext = Arrays.copyOfRange(buffered, offset, buffered.length);
                    break;
                }

                final int packetEnd = offset + packetLength;
                final byte[] packet = Arrays.copyOfRange(buffered, offset, packetEnd);
                output.writeBytes(modifyServerHandshakePacket(packet));
                offset = packetEnd;
            }

            if (serverHandshakeComplete && offset < buffered.length) {
                final byte[] encryptedTail = Arrays.copyOfRange(buffered, offset, buffered.length);
                final HabboRC4 cipher = serverDecrypt;

                if (cipher != null) {
                    cipher.parse(encryptedTail);
                }

                output.writeBytes(encryptedTail);
            }

            if (output.size() == 0) {
                event.cancel = true;
                return;
            }

            event.cancel = false;
            event.buffer = output.toByteArray();
        }

        @Override
        public void gearthToServer(final NitroPacketEvent event) throws Exception {
            if (serverHandshakeComplete) {
                applyCipher(serverEncrypt, event, false);
                return;
            }

            requireState(clientSharedKey == null,
                    "Cannot send packets while waiting for the server Diffie-Hellman response.");

            final HPacket packet = HPacketFormat.EVA_WIRE.createPacket(event.buffer);

            if (isPacket(packet, HMessage.Direction.TOSERVER, COMPLETE_DIFFIE_HANDSHAKE)) {
                requireState(serverParametersReceived, "Client completed Diffie-Hellman before initialization.");
                requireState(clientSharedKey == null, "Client completed Diffie-Hellman twice.");

                final String encryptedPublicKey = packet.readString();
                final byte[] negotiatedClientKey = this.withClient.getSharedKey(encryptedPublicKey);
                final HPacket packetToSend = HPacketFormat.EVA_WIRE.createPacket(packet.headerId());

                packetToSend.appendString(this.withServer.getPublicKey());

                event.buffer = packetToSend.toBytes();
                this.clientSharedKey = negotiatedClientKey;
            }
        }
    }
}
