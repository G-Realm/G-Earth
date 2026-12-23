package gearth.app.protocol.crypto;

public class HabboEncryption {

    private final HabboRSACrypto crypto;
    private final HabboDiffieHellman diffie;

    public HabboEncryption(String e, String n) {
        this.crypto = new HabboRSACrypto(e, n);
        this.diffie = new HabboDiffieHellman(this.crypto, HabboDiffieHellman.Role.CLIENT);
    }

    public HabboEncryption(String e, String n, String d) {
        this.crypto = new HabboRSACrypto(e, n, d);
        this.diffie = new HabboDiffieHellman(this.crypto, HabboDiffieHellman.Role.SERVER);
    }

    public HabboRSACrypto getCrypto() {
        return crypto;
    }

    public HabboDiffieHellman getDiffie() {
        return diffie;
    }

}
