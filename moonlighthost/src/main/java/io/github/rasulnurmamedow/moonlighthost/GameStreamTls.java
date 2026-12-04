package io.github.rasulnurmamedow.moonlighthost;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Vector;

import org.bouncycastle.crypto.params.AsymmetricKeyParameter;
import org.bouncycastle.crypto.util.PrivateKeyFactory;
import org.bouncycastle.tls.Certificate;
import org.bouncycastle.tls.CertificateRequest;
import org.bouncycastle.tls.ClientCertificateType;
import org.bouncycastle.tls.DefaultTlsServer;
import org.bouncycastle.tls.HashAlgorithm;
import org.bouncycastle.tls.ProtocolVersion;
import org.bouncycastle.tls.SignatureAlgorithm;
import org.bouncycastle.tls.SignatureAndHashAlgorithm;
import org.bouncycastle.tls.TlsCredentialedSigner;
import org.bouncycastle.tls.TlsServerProtocol;
import org.bouncycastle.tls.TlsUtils;
import org.bouncycastle.tls.crypto.TlsCertificate;
import org.bouncycastle.tls.crypto.TlsCryptoParameters;
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner;
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCertificate;
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto;

/**
 * TLS for the HTTPS port (47984), done with Bouncy Castle instead of the platform's SSLServerSocket.
 *
 * Moonlight for iOS, Switch and Linux (moonlight-embedded's mkcert) makes a client certificate whose
 * key usage is only keyCertSign + cRLSign. Android's BoringSSL refuses such a certificate in client
 * authentication (KEY_USAGE_BIT_INCORRECT), so those clients paired by PIN but could never reach
 * applist or launch. Sunshine and GeForce Experience accept them: what makes a client trusted in
 * GameStream is the pinned certificate from pairing, checked by {@link HostIdentity#isPaired}, not
 * its key usage. Here the key usage is not checked; the client's CertificateVerify signature still is,
 * so a client must hold the private key of the certificate it presents.
 */
final class GameStreamTls {
    /** One accepted connection: its plaintext streams and the client's certificate, if it sent one */
    static final class Connection {
        final InputStream in;
        final OutputStream out;
        final X509Certificate clientCert;
        private final TlsServerProtocol protocol;

        Connection(TlsServerProtocol protocol, X509Certificate clientCert) {
            this.protocol = protocol;
            this.in = protocol.getInputStream();
            this.out = protocol.getOutputStream();
            this.clientCert = clientCert;
        }

        void close() {
            try { protocol.close(); } catch (IOException ignored) {}
        }
    }

    private final BcTlsCrypto crypto;
    private final AsymmetricKeyParameter privateKey;
    private final byte[] certificateDer;

    GameStreamTls(HostIdentity identity, SecureRandom random) throws Exception {
        crypto = new LenientCrypto(random);
        privateKey = PrivateKeyFactory.createKey(identity.privateKey.getEncoded());
        certificateDer = identity.certificate.getEncoded();
    }

    /** Runs the server handshake on {@code socket}, asking for (not requiring) a client certificate */
    Connection accept(Socket socket) throws IOException {
        TlsServerProtocol protocol = new TlsServerProtocol(socket.getInputStream(), socket.getOutputStream());
        Server server = new Server();
        protocol.accept(server);
        return new Connection(protocol, server.clientCert);
    }

    private final class Server extends DefaultTlsServer {
        X509Certificate clientCert;

        Server() { super(crypto); }

        @Override
        protected ProtocolVersion[] getSupportedVersions() {
            // Every Moonlight client speaks TLS 1.2, which keeps the server signature PKCS#1 v1.5
            return ProtocolVersion.TLSv12.only();
        }

        @Override
        protected TlsCredentialedSigner getRSASignerCredentials() throws IOException {
            Certificate chain = new Certificate(new TlsCertificate[]{crypto.createCertificate(certificateDer)});
            SignatureAndHashAlgorithm sigAlg = new SignatureAndHashAlgorithm(HashAlgorithm.sha256, SignatureAlgorithm.rsa);
            return new BcDefaultTlsCredentialedSigner(new TlsCryptoParameters(context), crypto, privateKey, chain, sigAlg);
        }

        @Override
        public CertificateRequest getCertificateRequest() {
            Vector<?> sigAlgs = TlsUtils.getDefaultSupportedSignatureAlgorithms(context);
            return new CertificateRequest(new short[]{ClientCertificateType.rsa_sign}, sigAlgs, null);
        }

        @Override
        public void notifyClientCertificate(Certificate certificate) throws IOException {
            if (certificate == null || certificate.isEmpty()) return;   // not paired: HTTPS answers as unpaired
            try {
                byte[] der = certificate.getCertificateAt(0).getEncoded();
                clientCert = (X509Certificate) CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(der));
            } catch (java.security.cert.CertificateException e) {
                throw new IOException("unreadable client certificate", e);
            }
        }
    }

    /** Bouncy Castle crypto whose certificates skip the key usage check (see the class comment) */
    private static final class LenientCrypto extends BcTlsCrypto {
        LenientCrypto(SecureRandom random) { super(random); }

        @Override
        public TlsCertificate createCertificate(byte[] encoding) throws IOException {
            return new BcTlsCertificate(this, encoding) {
                @Override
                protected boolean supportsKeyUsage(int keyUsageBits) { return true; }

                @Override
                protected void validateKeyUsage(int keyUsageBits) {}
            };
        }
    }
}
