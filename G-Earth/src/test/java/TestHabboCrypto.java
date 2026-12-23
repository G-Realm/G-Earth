import gearth.app.protocol.connection.proxy.nitro.NitroConstants;
import gearth.app.protocol.connection.proxy.nitro.NitroPacketEvent;
import gearth.app.protocol.crypto.HabboCryptoException;
import gearth.app.protocol.crypto.HabboDiffieHellman;
import gearth.app.protocol.crypto.HabboRC4;
import gearth.app.protocol.crypto.HabboRSACrypto;
import gearth.app.services.nitro.hotels.Habbo;
import gearth.protocol.HMessage;
import gearth.protocol.HPacket;
import gearth.services.packet_info.PacketInfo;
import gearth.services.packet_info.PacketInfoManager;
import org.bouncycastle.util.encoders.Hex;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAKeyGenParameterSpec;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestHabboCrypto {

    private static final int INIT_TO_CLIENT = 101;
    private static final int COMPLETE_TO_SERVER = 202;
    private static final int COMPLETE_TO_CLIENT = 303;

    private static String serverExponent;
    private static String serverModulus;
    private static String serverPrivateExponent;

    @BeforeAll
    public static void createServerKeyPair() throws Exception {
        final KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(new RSAKeyGenParameterSpec(1024, RSAKeyGenParameterSpec.F4));

        final KeyPair pair = generator.generateKeyPair();
        final RSAPublicKey publicKey = (RSAPublicKey) pair.getPublic();
        final RSAPrivateKey privateKey = (RSAPrivateKey) pair.getPrivate();

        serverExponent = publicKey.getPublicExponent().toString(16);
        serverModulus = publicKey.getModulus().toString(16);
        serverPrivateExponent = privateKey.getPrivateExponent().toString(16);

        assertEquals("10001", serverExponent);
    }

    @Test
    public void translatesEncryptedTrafficInBothDirectionsAndAcrossFragments() throws Exception {
        final Handshake handshake = completeHandshake(true);
        final HabboRC4 browserToProxy = new HabboRC4(handshake.clientSharedKey());
        final HabboRC4 proxyToBrowser = new HabboRC4(handshake.clientSharedKey());
        final HabboRC4 serverToProxy = new HabboRC4(handshake.serverSharedKey());
        final HabboRC4 proxyToServer = new HabboRC4(handshake.serverSharedKey());

        final byte[] clientPlaintext = new HPacket(404, "from-client").toBytes();
        final byte[] clientCiphertext = clientPlaintext.clone();
        browserToProxy.parse(clientCiphertext);

        final NitroPacketEvent fromClient = new NitroPacketEvent(clientCiphertext);
        handshake.modifier().clientToGearth(fromClient);
        assertArrayEquals(clientPlaintext, fromClient.buffer);

        handshake.modifier().gearthToServer(fromClient);
        assertFalse(Arrays.equals(clientPlaintext, fromClient.buffer));
        proxyToServer.parse(fromClient.buffer);
        assertArrayEquals(clientPlaintext, fromClient.buffer);

        final byte[] serverPlaintext = new HPacket(505, "from-server").toBytes();
        final byte[] serverCiphertext = serverPlaintext.clone();
        serverToProxy.parse(serverCiphertext);

        final NitroPacketEvent fromServer = new NitroPacketEvent(serverCiphertext);
        handshake.modifier().serverToGearth(fromServer);
        assertArrayEquals(serverPlaintext, fromServer.buffer);

        final byte[] loggerBuffer = fromServer.buffer;
        handshake.modifier().gearthToClient(fromServer);
        assertNotSame(loggerBuffer, fromServer.buffer);
        assertArrayEquals(serverPlaintext, loggerBuffer);

        proxyToBrowser.parse(fromServer.buffer);
        assertArrayEquals(serverPlaintext, fromServer.buffer);

        final byte[] fragmentedPlaintext = new HPacket(606, "fragmented-client-packet").toBytes();
        final byte[] fragmentedCiphertext = fragmentedPlaintext.clone();
        browserToProxy.parse(fragmentedCiphertext);

        final int firstSplit = 3;
        final int secondSplit = fragmentedCiphertext.length - 4;
        final byte[][] fragments = {
                Arrays.copyOfRange(fragmentedCiphertext, 0, firstSplit),
                Arrays.copyOfRange(fragmentedCiphertext, firstSplit, secondSplit),
                Arrays.copyOfRange(fragmentedCiphertext, secondSplit, fragmentedCiphertext.length)
        };
        final ByteArrayOutputStream gearthPlaintext = new ByteArrayOutputStream();
        final ByteArrayOutputStream serverPlaintextResult = new ByteArrayOutputStream();

        for (final byte[] fragment : fragments) {
            final NitroPacketEvent event = new NitroPacketEvent(fragment);
            handshake.modifier().clientToGearth(event);
            gearthPlaintext.writeBytes(event.buffer);

            handshake.modifier().gearthToServer(event);
            proxyToServer.parse(event.buffer);
            serverPlaintextResult.writeBytes(event.buffer);
        }

        assertArrayEquals(fragmentedPlaintext, gearthPlaintext.toByteArray());
        assertArrayEquals(fragmentedPlaintext, serverPlaintextResult.toByteArray());
    }

    @Test
    public void keepsServerToClientTrafficPlainWhenTheServerDisablesIt() throws Exception {
        final Handshake handshake = completeHandshake(false);
        final byte[] plaintext = new HPacket(707, "unencrypted-server-packet").toBytes();
        final NitroPacketEvent event = new NitroPacketEvent(plaintext);

        handshake.modifier().serverToGearth(event);
        assertSame(plaintext, event.buffer);

        handshake.modifier().gearthToClient(event);
        assertSame(plaintext, event.buffer);

        final HabboRC4 browserToProxy = new HabboRC4(handshake.clientSharedKey());
        final HabboRC4 proxyToServer = new HabboRC4(handshake.serverSharedKey());
        final byte[] clientPlaintext = new HPacket(808, "client-encryption-is-always-on").toBytes();
        final byte[] clientCiphertext = clientPlaintext.clone();
        browserToProxy.parse(clientCiphertext);

        final NitroPacketEvent fromClient = new NitroPacketEvent(clientCiphertext);
        handshake.modifier().clientToGearth(fromClient);
        assertArrayEquals(clientPlaintext, fromClient.buffer);

        handshake.modifier().gearthToServer(fromClient);
        proxyToServer.parse(fromClient.buffer);
        assertArrayEquals(clientPlaintext, fromClient.buffer);
    }

    @Test
    public void preservesAnOmittedServerEncryptionFlag() throws Exception {
        final Handshake handshake = completeHandshake(null);
        final byte[] plaintext = new HPacket(909, "unencrypted-without-flag").toBytes();
        final NitroPacketEvent event = new NitroPacketEvent(plaintext);

        handshake.modifier().serverToGearth(event);
        handshake.modifier().gearthToClient(event);

        assertSame(plaintext, event.buffer);

        final HabboRC4 browserToProxy = new HabboRC4(handshake.clientSharedKey());
        final HabboRC4 proxyToServer = new HabboRC4(handshake.serverSharedKey());
        final byte[] clientPlaintext = new HPacket(910, "client-still-encrypted").toBytes();
        final byte[] clientCiphertext = clientPlaintext.clone();
        browserToProxy.parse(clientCiphertext);

        final NitroPacketEvent fromClient = new NitroPacketEvent(clientCiphertext);
        handshake.modifier().clientToGearth(fromClient);
        handshake.modifier().gearthToServer(fromClient);
        proxyToServer.parse(fromClient.buffer);

        assertArrayEquals(clientPlaintext, fromClient.buffer);
    }

    @Test
    public void rejectsTrafficWhileWaitingForTheServerCompleteResponse() {
        final IllegalStateException error = assertThrows(IllegalStateException.class, () ->
                completeHandshake(true, modifier -> modifier.gearthToServer(
                        new NitroPacketEvent(new HPacket(1001, "too-early").toBytes())
                ), null)
        );

        assertEquals("Cannot send packets while waiting for the server Diffie-Hellman response.",
                error.getMessage());
    }

    @Test
    public void handlesFragmentedCompleteResponsesFollowedByStreamBytes() throws Exception {
        final byte[] firstPacket = new HPacket(1102, "first-stream-packet").toBytes();

        completeHandshake(true, modifier -> { }, firstPacket, true);
        completeHandshake(false, modifier -> { }, firstPacket, true);
        completeHandshake(null, modifier -> { }, firstPacket, true);
    }

    @Test
    public void rejectsInvalidClearPacketLengthsBeforeBuffering() {
        for (final int payloadLength : new int[] { -1, 0, 1, NitroConstants.WEBSOCKET_BUFFER_SIZE }) {
            final Habbo.HabboPacketModifier modifier = new Habbo.HabboPacketModifier(
                    serverExponent, serverModulus, PacketInfoManager.EMPTY
            );
            final byte[] lengthPrefix = ByteBuffer.allocate(Integer.BYTES)
                    .putInt(payloadLength)
                    .array();

            assertThrows(IllegalStateException.class, () ->
                    modifier.serverToGearth(new NitroPacketEvent(lengthPrefix))
            );
        }
    }

    @Test
    public void rejectsInvalidDiffieHellmanPublicValues() throws Exception {
        final HabboDiffieHellman server = new HabboDiffieHellman(
                new HabboRSACrypto(serverExponent, serverModulus, serverPrivateExponent),
                HabboDiffieHellman.Role.SERVER
        );
        final HabboRSACrypto publicCrypto = new HabboRSACrypto(serverExponent, serverModulus);

        for (final String value : List.of("0", "1", server.getDHPrime().toString())) {
            final String encryptedValue = Hex.toHexString(
                    publicCrypto.Encrypt(value.getBytes(StandardCharsets.US_ASCII))
            );

            assertThrows(HabboCryptoException.class, () -> server.getSharedKey(encryptedValue));
        }

        final HabboRSACrypto signingCrypto = new HabboRSACrypto(
                serverExponent, serverModulus, serverPrivateExponent
        );
        final HabboDiffieHellman client = new HabboDiffieHellman(
                publicCrypto, HabboDiffieHellman.Role.CLIENT
        );
        final String signedPrime = Hex.toHexString(signingCrypto.Sign(
                "23".getBytes(StandardCharsets.US_ASCII)
        ));
        final String signedInvalidGenerator = Hex.toHexString(signingCrypto.Sign(
                "1".getBytes(StandardCharsets.US_ASCII)
        ));

        assertThrows(HabboCryptoException.class, () ->
                client.doHandshake(signedPrime, signedInvalidGenerator)
        );
    }

    @Test
    public void rc4MatchesThePublishedTestVector() {
        final byte[] data = "Plaintext".getBytes(StandardCharsets.US_ASCII);

        new HabboRC4("Key".getBytes(StandardCharsets.US_ASCII)).parse(data);

        assertEquals("bbf316e8d940af0ad3", Hex.toHexString(data));
        assertThrows(IllegalArgumentException.class, () -> new HabboRC4(new byte[0]));
    }

    private static Handshake completeHandshake(final Boolean serverClientEncryption) throws Exception {
        return completeHandshake(serverClientEncryption, modifier -> { }, null, false);
    }

    private static Handshake completeHandshake(final Boolean serverClientEncryption,
                                               final HandshakeStep afterClientComplete,
                                               final byte[] firstServerPacket) throws Exception {
        return completeHandshake(serverClientEncryption, afterClientComplete, firstServerPacket, false);
    }

    private static Handshake completeHandshake(final Boolean serverClientEncryption,
                                               final HandshakeStep afterClientComplete,
                                               final byte[] firstServerPacket,
                                               final boolean deliverFirstPacketBeforeComplete) throws Exception {
        final PacketInfoManager packetInfoManager = new PacketInfoManager("test", List.of(
                new PacketInfo(HMessage.Direction.TOCLIENT, INIT_TO_CLIENT,
                        null, "InitDiffieHandshake", null, "test"),
                new PacketInfo(HMessage.Direction.TOSERVER, COMPLETE_TO_SERVER,
                        null, "CompleteDiffieHandshake", null, "test"),
                new PacketInfo(HMessage.Direction.TOCLIENT, COMPLETE_TO_CLIENT,
                        null, "CompleteDiffieHandshake", null, "test")
        ));

        final Habbo hotel = new Habbo();
        final String launcher = "\"" + serverModulus.toUpperCase(Locale.ROOT) + "\",\"10001\"";
        final String modifiedLauncher = new String(hotel.checkAsset(
                "images.habbo.com",
                "/HabboAirLauncher.browser.js",
                launcher.getBytes(StandardCharsets.UTF_8)
        ), StandardCharsets.UTF_8);
        final Matcher proxyKey = Pattern.compile("\"([0-9a-f]+)\",\"3\"", Pattern.CASE_INSENSITIVE)
                .matcher(modifiedLauncher);

        assertTrue(proxyKey.find());

        final Habbo.HabboPacketModifier modifier = (Habbo.HabboPacketModifier)
                hotel.createPacketModifier("wss://example.invalid", packetInfoManager);
        final HabboDiffieHellman server = new HabboDiffieHellman(
                new HabboRSACrypto(serverExponent, serverModulus, serverPrivateExponent),
                HabboDiffieHellman.Role.SERVER
        );
        final HabboDiffieHellman client = new HabboDiffieHellman(
                new HabboRSACrypto("3", proxyKey.group(1)),
                HabboDiffieHellman.Role.CLIENT
        );

        final HPacket serverInit = new HPacket(
                INIT_TO_CLIENT,
                server.getSignedPrime(),
                server.getSignedGenerator()
        );
        final byte[] clientFacingInit = sendServerFragments(modifier, serverInit.toBytes());

        final HPacket clientInit = new HPacket(clientFacingInit);
        assertEquals(INIT_TO_CLIENT, clientInit.headerId());
        client.doHandshake(clientInit.readString(), clientInit.readString());
        assertEquals(1, clientInit.isEOF());

        final HPacket clientComplete = new HPacket(COMPLETE_TO_SERVER, client.getPublicKey());
        final NitroPacketEvent clientCompleteEvent = new NitroPacketEvent(clientComplete.toBytes());
        modifier.clientToGearth(clientCompleteEvent);
        assertArrayEquals(clientComplete.toBytes(), clientCompleteEvent.buffer);

        modifier.gearthToServer(clientCompleteEvent);

        final HPacket serverFacingComplete = new HPacket(clientCompleteEvent.buffer);
        assertEquals(COMPLETE_TO_SERVER, serverFacingComplete.headerId());
        final byte[] serverSharedKey = server.getSharedKey(serverFacingComplete.readString());
        assertEquals(1, serverFacingComplete.isEOF());

        afterClientComplete.run(modifier);

        final HPacket serverComplete = new HPacket(COMPLETE_TO_CLIENT, server.getPublicKey());

        if (serverClientEncryption != null) {
            serverComplete.appendBoolean(serverClientEncryption);
        }

        final ByteArrayOutputStream serverWire = new ByteArrayOutputStream();
        serverWire.writeBytes(serverComplete.toBytes());

        if (firstServerPacket != null) {
            final byte[] wirePacket = firstServerPacket.clone();

            if (Boolean.TRUE.equals(serverClientEncryption)) {
                new HabboRC4(serverSharedKey).parse(wirePacket);
            }

            serverWire.writeBytes(wirePacket);
        }

        final byte[] modifiedServerOutput = sendServerFragments(modifier, serverWire.toByteArray());
        final int completePacketLength = Integer.BYTES + ByteBuffer.wrap(modifiedServerOutput).getInt();
        final byte[] clientCompleteBuffer = Arrays.copyOfRange(
                modifiedServerOutput, 0, completePacketLength
        );
        final byte[] firstServerPlaintext = Arrays.copyOfRange(
                modifiedServerOutput, completePacketLength, modifiedServerOutput.length
        );
        final NitroPacketEvent serverCompleteEvent = new NitroPacketEvent(clientCompleteBuffer);

        final HPacket clientFacingComplete = new HPacket(serverCompleteEvent.buffer);
        assertEquals(COMPLETE_TO_CLIENT, clientFacingComplete.headerId());
        final byte[] clientSharedKey = client.getSharedKey(clientFacingComplete.readString());

        if (serverClientEncryption == null) {
            assertEquals(1, clientFacingComplete.isEOF());
        } else {
            assertEquals(serverClientEncryption, clientFacingComplete.readBoolean());
        }

        assertEquals(1, clientFacingComplete.isEOF());

        NitroPacketEvent firstPacketEvent = null;

        if (firstServerPacket != null) {
            assertArrayEquals(firstServerPacket, firstServerPlaintext);
            firstPacketEvent = new NitroPacketEvent(firstServerPlaintext);

            if (deliverFirstPacketBeforeComplete) {
                modifier.gearthToClient(firstPacketEvent);
                assertTrue(firstPacketEvent.cancel);
            }
        }

        final byte[] plaintextComplete = serverCompleteEvent.buffer;
        modifier.gearthToClient(serverCompleteEvent);

        if (deliverFirstPacketBeforeComplete) {
            assertFalse(serverCompleteEvent.cancel);
            assertSame(plaintextComplete, serverCompleteEvent.buffer);
            assertArrayEquals(plaintextComplete, serverCompleteEvent.buffer);
            assertEquals(1, serverCompleteEvent.getFollowUpBuffers().size());

            final byte[] browserFacingFirstPacket = serverCompleteEvent
                    .getFollowUpBuffers().getFirst().clone();

            if (Boolean.TRUE.equals(serverClientEncryption)) {
                new HabboRC4(clientSharedKey).parse(browserFacingFirstPacket);
            }

            assertArrayEquals(firstServerPacket, browserFacingFirstPacket);
        } else {
            assertSame(plaintextComplete, serverCompleteEvent.buffer);
            assertArrayEquals(plaintextComplete, serverCompleteEvent.buffer);
            assertTrue(serverCompleteEvent.getFollowUpBuffers().isEmpty());
        }

        if (firstPacketEvent != null && !deliverFirstPacketBeforeComplete) {
            modifier.gearthToClient(firstPacketEvent);

            if (Boolean.TRUE.equals(serverClientEncryption)) {
                new HabboRC4(clientSharedKey).parse(firstPacketEvent.buffer);
            }

            assertArrayEquals(firstServerPacket, firstPacketEvent.buffer);
        }

        return new Handshake(modifier, clientSharedKey, serverSharedKey);
    }

    private static byte[] sendServerFragments(final Habbo.HabboPacketModifier modifier,
                                              final byte[] buffer) throws Exception {
        final int[] fragmentEnds = { 3, buffer.length - 1, buffer.length };
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        int offset = 0;

        for (final int fragmentEnd : fragmentEnds) {
            if (fragmentEnd <= offset) {
                continue;
            }

            final NitroPacketEvent event = new NitroPacketEvent(
                    Arrays.copyOfRange(buffer, offset, fragmentEnd)
            );
            modifier.serverToGearth(event);

            if (offset == 0) {
                assertTrue(event.cancel);
            }

            if (!event.cancel) {
                output.writeBytes(event.buffer);
            }

            offset = fragmentEnd;
        }

        assertEquals(buffer.length, offset);
        assertTrue(output.size() > 0);
        return output.toByteArray();
    }

    @FunctionalInterface
    private interface HandshakeStep {
        void run(Habbo.HabboPacketModifier modifier) throws Exception;
    }

    private record Handshake(Habbo.HabboPacketModifier modifier,
                             byte[] clientSharedKey,
                             byte[] serverSharedKey) {
    }
}
