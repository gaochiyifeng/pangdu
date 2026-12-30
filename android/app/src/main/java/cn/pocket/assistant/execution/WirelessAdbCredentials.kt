package cn.pocket.assistant.execution

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.cert.X509Certificate
import java.util.Date

/** Pure credential generation; wrapping, persistence and existing-key reuse stay in WirelessAdb. */
internal object WirelessAdbCredentials {
    fun generate(): Pair<KeyPair, X509Certificate> {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val name = X500Name("CN=Pangdu ADB")
        val now = System.currentTimeMillis()
        val cert = JcaX509CertificateConverter().getCertificate(
            JcaX509v3CertificateBuilder(name, BigInteger.valueOf(now), Date(now - 60_000),
                Date(now + 3650L * 86400_000), name, pair.public)
                .build(JcaContentSignerBuilder("SHA256withRSA").build(pair.private))
        )
        return pair to cert
    }
}
