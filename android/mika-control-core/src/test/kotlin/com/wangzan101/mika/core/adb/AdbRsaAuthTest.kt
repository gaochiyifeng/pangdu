package com.wangzan101.mika.core.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher

class AdbRsaAuthTest {

    @Test
    fun testRsaAuthFlowWithSignatureAndPublicKey() {
        val identity = AdbIdentity.generate("test-device")
        val tls = AdbTls(identity, { _, _, _ -> byteArrayOf() })

        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newSingleThreadExecutor()

        val serverFuture = executor.submit {
            server.accept().use { clientSocket ->
                clientSocket.soTimeout = 5000
                val input = DataInputStream(clientSocket.getInputStream())
                val output = clientSocket.getOutputStream()

                // 1. 客户端发送 CNXN
                val initialCnxn = AdbMessage.read(input)
                assertNotNull(initialCnxn)
                assertEquals(AdbMessage.CNXN, initialCnxn!!.command)

                // 2. 服务端回复 AUTH TOKEN
                val token = ByteArray(20) { (it + 1).toByte() }
                output.write(AdbMessage(AdbMessage.AUTH, AdbMessage.AUTH_TOKEN, 0, token).encode())
                output.flush()

                // 3. 客户端应该回复 AUTH SIGNATURE
                val authSig = AdbMessage.read(input)
                assertNotNull(authSig)
                assertEquals(AdbMessage.AUTH, authSig!!.command)
                assertEquals(AdbMessage.AUTH_SIGNATURE, authSig.arg0)

                // 验证签名能用公钥解密并还原 token
                val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
                cipher.init(Cipher.DECRYPT_MODE, identity.publicKey)
                val decrypted = cipher.doFinal(authSig.data)
                assertTrue("Decrypted data should contain the token", decrypted.takeLast(20).toByteArray().contentEquals(token))

                // 4. 服务端再次发送 AUTH TOKEN (模拟首次连接设备未信任公钥)
                output.write(AdbMessage(AdbMessage.AUTH, AdbMessage.AUTH_TOKEN, 0, token).encode())
                output.flush()

                // 5. 客户端应该回复 AUTH RSAPUBLICKEY
                val authKey = AdbMessage.read(input)
                assertNotNull(authKey)
                assertEquals(AdbMessage.AUTH, authKey!!.command)
                assertEquals(AdbMessage.AUTH_RSAPUBLICKEY, authKey.arg0)
                val keyReceived = authKey.data.toString(Charsets.UTF_8).trimEnd('\u0000')
                assertEquals(identity.adbPublicKey, keyReceived)

                // 6. 服务端接受公钥，返回 CNXN
                val banner = "device::ro.product.name=mock;features=cmd\u0000".toByteArray(Charsets.UTF_8)
                output.write(AdbMessage(AdbMessage.CNXN, AdbMessage.VERSION, 4096, banner).encode())
                output.flush()
            }
        }

        val conn = AdbConnection.open("127.0.0.1", server.localPort, tls, timeoutMs = 5000)
        try {
            assertEquals("device::ro.product.name=mock;features=cmd", conn.banner)
            serverFuture.get(5, TimeUnit.SECONDS)
        } finally {
            conn.close()
            server.close()
            executor.shutdownNow()
        }
    }
}
