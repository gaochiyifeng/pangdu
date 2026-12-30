package cn.pocket.assistant.pc

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec

class TunnelTest {
    private fun ephemeralPhoneProof(): PhoneProof {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
        return PhoneProof(kp.public as RSAPublicKey, kp.private)
    }

    private fun findRepoEngineeringRoot(): File? {
        val candidates = listOf(
            File("D:/手机端中转聊天软件/02-开发工作区/工程"),
            File("../..").canonicalFile,
            File("..").canonicalFile
        )
        return candidates.firstOrNull { File(it, "pc/pangdu-link/build/LinkChecks.exe").isFile }
    }

    private fun findPython(): String? {
        val candidates = listOf(
            "D:/project/anaconda/anaconda/python.exe",
            "python3",
            "python"
        )
        for (cmd in candidates) {
            if (cmd.contains('/') && !File(cmd).isFile) continue
            val ok = runCatching {
                val p = ProcessBuilder(cmd, "-c", "import sys; print(sys.version_info[0])").start()
                p.waitFor() == 0
            }.getOrDefault(false)
            if (ok) return cmd
        }
        return null
    }

    @Test
    fun tunnelBookmarkDecodeRestoreAndScanReview() {
        val fp = Computer.fingerprint("sample-host-key".toByteArray())
        val raw = JSONObject()
            .put("type", "pangdu-pc")
            .put("v", 1)
            .put("name", "免配置测试电脑")
            .put("host", "192.0.2.42")
            .put("user", "tester")
            .put("port", 21120)
            .put("fingerprint", fp)
            .put("mode", "tunnel")
            .put("relay", "https://relay.example.com/pangdu-relay")
            .toString()

        val pc = Computer.decode(raw)
        assertTrue(pc.isTunnel)
        assertEquals(21120, pc.port)
        assertEquals("https://relay.example.com/pangdu-relay", pc.relay)
        assertEquals(Computer.ROUTE_AUTO, pc.routePolicy)

        val saved = pc.copy(routePolicy = Computer.ROUTE_RELAY, lastConnected = 98765L)
        val restored = Computer.restore(saved.bookmark())
        assertEquals(saved, restored)
        assertEquals("tunnel", saved.bookmark().getString("mode"))
        assertEquals("https://relay.example.com/pangdu-relay", saved.bookmark().getString("relay"))
        assertEquals("relay", saved.bookmark().getString("routePolicy"))

        // Production validation rejects non-HTTPS and loopback relay URLs.
        for (badRelay in listOf(
            "http://portal.example.com/pangdu-relay",
            "http://127.0.0.1:8080",
            "https://localhost/relay",
            "https://foo.localhost/relay",
            "ws://portal.example.com/pangdu-relay"
        )) {
            assertThrows(badRelay, IllegalArgumentException::class.java) {
                pc.copy(relay = badRelay).checked()
            }
        }
        assertThrows(IllegalArgumentException::class.java) { pc.copy(mode = "magic").checked() }
        assertThrows(IllegalArgumentException::class.java) { pc.copy(routePolicy = "any").checked() }

        // reviewScan distinguishes ssh vs tunnel on the same fingerprint and preserves routePolicy.
        val existingSsh = pc.copy(id = "00000000-0000-0000-0000-000000000001", mode = Computer.MODE_SSH, port = 22, relay = "")
        val existingTunnel = pc.copy(
            id = "00000000-0000-0000-0000-000000000002",
            routePolicy = Computer.ROUTE_DIRECT,
            pairedPhone = "a".repeat(64)
        )
        val rescan = pc.copy(host = "192.0.2.88")
        val merged = Computer.reviewScan(rescan, listOf(existingSsh, existingTunnel))
        assertNotNull(merged)
        assertEquals(existingTunnel.id, merged!!.id)
        assertEquals("192.0.2.88", merged.host)
        assertEquals(Computer.ROUTE_DIRECT, merged.routePolicy)
        assertEquals("a".repeat(64), merged.pairedPhone)

        // v2 pairing QR with tunnel mode and empty user is valid.
        val v2 = JSONObject(raw)
            .put("v", 2)
            .put("user", "")
            .put("pair", "0123456789abcdef0123456789abcdef")
            .toString()
        val invite = PcInvite.parse(v2)
        assertTrue(invite.computer.isTunnel)
        assertEquals("0123456789abcdef0123456789abcdef", invite.code)
        assertEquals("https://relay.example.com/pangdu-relay", invite.computer.relay)
    }

    @Test
    fun cryptoPrimitivesMatchExpectedVectors() {
        val kp = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val pub = kp.public as ECPublicKey
        val point65 = TunnelCrypto.encodePoint(pub)
        assertEquals(65, point65.size)
        assertEquals(0x04.toByte(), point65[0])
        val decoded = TunnelCrypto.decodePoint(point65)
        assertEquals(pub.w.affineX, decoded.w.affineX)
        assertEquals(pub.w.affineY, decoded.w.affineY)

        val fp = TunnelCrypto.fingerprintFromPoint(point65)
        assertTrue(fp.matches(Regex("SHA256:[A-Za-z0-9+/]{43}")))

        // Verify DER -> P1363 -> DER round-trip verification via verifyEcdsaP1363.
        val msg = "pangdu-tunnel-test-payload".toByteArray(Charsets.UTF_8)
        val derSig = Signature.getInstance("SHA256withECDSA").run {
            initSign(kp.private)
            update(msg)
            sign()
        }
        val p1363 = derToP1363(derSig)
        assertTrue(TunnelCrypto.verifyEcdsaP1363(point65, msg, p1363))
        val tampered = p1363.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        assertFalse(TunnelCrypto.verifyEcdsaP1363(point65, msg, tampered))

        val code = "0123456789abcdef0123456789abcdef"
        val expectedHash = MessageDigest.getInstance("SHA-256")
            .digest("pangdu-relay-pair-v1|$code".toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02x".format(it) }
        assertEquals(expectedHash, TunnelCrypto.pairHash(code))

        val proof = ephemeralPhoneProof()
        val hostId = "b".repeat(64)
        val hello = proof.relayConnect(hostId, 1700000000000L, "c".repeat(32))
        assertEquals("connect", hello.getString("type"))
        assertEquals(hostId, hello.getString("hostId"))
        assertTrue(hello.getString("signature").length > 100)
    }

    @Test
    fun fixedRoutePolicyNeverSilentlyDowngrades() {
        val fp = Computer.fingerprint("route-policy-host".toByteArray())
        val pcRelayOnly = Computer(
            name = "仅中继测试",
            host = "192.0.2.10",
            user = "u",
            port = 21120,
            fingerprint = fp,
            mode = Computer.MODE_TUNNEL,
            relay = "http://127.0.0.1:1",
            routePolicy = Computer.ROUTE_RELAY
        )
        val term = PcTerminal()
        try {
            assertThrows(Exception::class.java) {
                term.connect(pcRelayOnly, null, allowLoopbackRelay = true)
            }
        } finally {
            term.close()
        }
    }

    @Test
    fun crossLanguageLanDirectE2eeWithRealWindowsLinkChecks() {
        val root = findRepoEngineeringRoot()
        assumeTrue("LinkChecks.exe not built on this host", root != null)
        val exe = File(root!!, "pc/pangdu-link/build/LinkChecks.exe")
        val proc = ProcessBuilder(exe.absolutePath, "--serve-interop")
            .redirectErrorStream(false)
            .start()
        try {
            val reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
            val writer = proc.outputStream.bufferedWriter(Charsets.UTF_8)
            val infoLine = reader.readLine()
            assertNotNull("C# interop host did not print startup JSON", infoLine)
            val info = JSONObject(infoLine!!)
            val port = info.getInt("port")
            val fp = info.getString("fingerprint")
            val invite = info.getString("invite")
            assertTrue(port in 1..65535)
            assertTrue(fp.startsWith("SHA256:"))

            // 1. TOFU: empty fingerprint must throw IdentityReview(changed=false)
            Socket("127.0.0.1", port).use { sock ->
                val review = assertThrows(IdentityReview::class.java) {
                    TunnelClient.connectOverSocket(sock, "127.0.0.1", "", "局域网直连")
                }
                assertEquals(fp, review.actual)
                assertFalse(review.changed)
            }

            // 2. MITM: mismatched fingerprint must throw IdentityReview(changed=true)
            Socket("127.0.0.1", port).use { sock ->
                val wrongFp = Computer.fingerprint("wrong-key".toByteArray())
                val review = assertThrows(IdentityReview::class.java) {
                    TunnelClient.connectOverSocket(sock, "127.0.0.1", wrongFp, "局域网直连")
                }
                assertEquals(fp, review.actual)
                assertTrue(review.changed)
            }

            // 3. Verified E2EE handshake + pairing + sequential inventory stream + per-phone revocation
            val proof = ephemeralPhoneProof()
            val pc = Computer(
                name = "WinInterop",
                host = "192.0.2.10",
                user = "win",
                port = port,
                fingerprint = fp,
                mode = Computer.MODE_TUNNEL
            )
            Socket("127.0.0.1", port).use { sock ->
                val connected = TunnelClient.connectOverSocket(sock, "127.0.0.1", fp, "局域网直连 · 免配置加密")
                connected.session.use { session ->
                    // Pair over stream 1
                    session.openStream("pair-phone").use { pairStream ->
                        proof.exchange(
                            pairStream.inputStream,
                            { s -> pairStream.outputStream.write(s.toByteArray(Charsets.UTF_8)); pairStream.outputStream.flush() },
                            pc,
                            invite
                        )
                    }

                    // Open stream 2 (inventory) on the same E2EE tunnel
                    session.openStream("inventory").use { invStream ->
                        val invLine = BufferedReader(InputStreamReader(invStream.inputStream, Charsets.UTF_8)).readLine()
                        assertNotNull(invLine)
                        assertTrue("Expected CODEX in inventory: $invLine", invLine!!.contains("CODEX"))
                    }

                    // Revoke phone on C# host -> active E2EE session must disconnect promptly
                    writer.write("revoke ${proof.id}\n")
                    writer.flush()
                    assertEquals("REVOKED", reader.readLine())

                    var dropped = false
                    val deadline = System.currentTimeMillis() + 3000
                    while (System.currentTimeMillis() < deadline) {
                        if (!session.connected) {
                            dropped = true
                            break
                        }
                        Thread.sleep(30)
                    }
                    assertTrue("Active E2EE session should close after phone revocation", dropped)
                }
            }

            writer.write("quit\n")
            writer.flush()
            assertEquals(0, proc.waitFor())
        } finally {
            proc.destroyForcibly()
        }
    }

    @Test(timeout = 25000)
    fun crossLanguageBlindRelayE2eeWithRealPythonRelayAndWindowsHost() {
        val root = findRepoEngineeringRoot()
        val python = findPython()
        assumeTrue("LinkChecks.exe or Python not available", root != null && python != null)
        val exe = File(root!!, "pc/pangdu-link/build/LinkChecks.exe")
        val portalDir = File(root, "portal")

        val relayScript = """
            import json, os, sys, threading
            sys.path.insert(0, os.getcwd())
            from pangdu_relay.relay import RelayHub, create_server
            stats = {"frames": 0, "leaked": 0}
            markers = [b"CODEX", b"pangdu-phone-v1", b"OK ", b"inventory", b"pair-phone"]
            def obs(payload):
                stats["frames"] += 1
                for m in markers:
                    if m in payload:
                        stats["leaked"] += 1
            hub = RelayHub()
            hub.frame_observer = obs
            srv = create_server("127.0.0.1", 0, hub=hub)
            t = threading.Thread(target=srv.serve_forever, daemon=True)
            t.start()
            print(json.dumps({"port": srv.server_address[1]}), flush=True)
            for line in sys.stdin:
                if line.strip() == "quit":
                    break
            srv.shutdown()
            srv.server_close()
            print(json.dumps(stats), flush=True)
        """.trimIndent()

        val scriptFile = File.createTempFile("pangdu-relay-interop-", ".py")
        scriptFile.writeText(relayScript, Charsets.UTF_8)
        val pyProc = ProcessBuilder(python!!, "-B", "-u", scriptFile.absolutePath)
            .directory(portalDir)
            .redirectErrorStream(false)
            .start()
        var csProc: Process? = null
        try {
            val pyOut = BufferedReader(InputStreamReader(pyProc.inputStream, Charsets.UTF_8))
            val pyIn = pyProc.outputStream.bufferedWriter(Charsets.UTF_8)
            val pyFirst = pyOut.readLine()
            if (pyFirst == null) fail("Python relay failed: " + pyProc.errorStream.bufferedReader().readText())
            val relayPort = JSONObject(pyFirst!!).getInt("port")
            val relayUrl = "http://127.0.0.1:$relayPort"

            csProc = ProcessBuilder(exe.absolutePath, "--serve-interop", relayUrl)
                .redirectErrorStream(false)
                .start()
            val csOut = BufferedReader(InputStreamReader(csProc.inputStream, Charsets.UTF_8))
            val csIn = csProc.outputStream.bufferedWriter(Charsets.UTF_8)
            val csFirst = csOut.readLine()
            if (csFirst == null) fail("C# host failed: " + csProc.errorStream.bufferedReader().readText())
            val csInfo = JSONObject(csFirst!!)
            assertTrue("Windows host failed to connect to Python relay", csInfo.getBoolean("relayConnected"))
            val fp = csInfo.getString("fingerprint")
            val invite = csInfo.getString("invite")

            val proof = ephemeralPhoneProof()
            val pcBase = Computer(
                name = "RelayInteropPC",
                host = "192.0.2.99", // unreachable doc IP; routePolicy=ROUTE_RELAY forces blind relay
                user = "win",
                port = csInfo.getInt("port"),
                fingerprint = fp,
                mode = Computer.MODE_TUNNEL,
                relay = relayUrl,
                routePolicy = Computer.ROUTE_RELAY
            )

            // Phase 1: First-time phone pairing across the blind relay using inviteCode (pairHash)
            val pairTerm = PcTerminal()
            try {
                val ep = pairTerm.connect(pcBase, null, proof = null, inviteCode = invite, allowLoopbackRelay = true)
                assertEquals(relayUrl, ep)
                assertEquals("加密中继（已固定）", pairTerm.routeKind)
                val pairInput = pairTerm.phoneChallenge(enroll = true)
                proof.exchange(pairInput, pairTerm::write, pcBase, invite)
            } finally {
                pairTerm.close()
            }

            // Give C# host a moment to sync updated phone allowlist to Python relay
            Thread.sleep(200)

            // Phase 2: Reconnect as paired phone across the blind relay, verify + fetch inventory
            val pairedPc = pcBase.copy(pairedPhone = proof.id)
            val workTerm = PcTerminal()
            try {
                val ep = workTerm.connect(pairedPc, null, proof = proof, allowLoopbackRelay = true)
                assertEquals(relayUrl, ep)
                val verifyInput = workTerm.phoneChallenge(enroll = false)
                proof.exchange(verifyInput, workTerm::write, pairedPc, "")
                workTerm.finishProjectLookup()

                val invInput = workTerm.inventory()
                val invLine = BufferedReader(InputStreamReader(invInput, Charsets.UTF_8)).readLine()
                assertNotNull(invLine)
                assertTrue("Expected CODEX via blind relay: $invLine", invLine!!.contains("CODEX"))
            } finally {
                workTerm.close()
            }

            // Phase 3: Revoke phone on C# -> relay immediately blocks subsequent reconnects
            csIn.write("revoke ${proof.id}\n")
            csIn.flush()
            assertEquals("REVOKED", csOut.readLine())
            Thread.sleep(200)

            val revokedTerm = PcTerminal()
            try {
                val rejected = assertThrows(RelayRejectedException::class.java) {
                    revokedTerm.connect(pairedPc, null, proof = proof, allowLoopbackRelay = true)
                }
                assertEquals("UNAUTHORIZED", rejected.code)
            } finally {
                revokedTerm.close()
            }

            csIn.write("quit\n")
            csIn.flush()
            assertEquals(0, csProc.waitFor())

            pyIn.write("quit\n")
            pyIn.flush()
            val statsLine = pyOut.readLine()
            assertNotNull(statsLine)
            val stats = JSONObject(statsLine!!)
            assertTrue("Relay should have forwarded E2EE binary frames", stats.getInt("frames") > 4)
            assertEquals("Blind relay must NEVER see plaintext!", 0, stats.getInt("leaked"))
        } finally {
            csProc?.destroyForcibly()
            pyProc.destroyForcibly()
            scriptFile.delete()
        }
    }

    @Test
    fun lanBeaconDiscoveryParsesHotspotAndProbesUdpLoopback() {
        val fp = Computer.fingerprint("beacon-host-key".toByteArray())
        val beaconJson = JSONObject()
            .put("type", "pangdu-beacon-v1")
            .put("v", 1)
            .put("name", "MyLaptop")
            .put("user", "alice")
            .put("host", "192.168.1.50")
            .put("altHost", "192.168.137.1")
            .put("port", 21120)
            .put("fingerprint", fp)
            .put("mode", "tunnel")
            .put("relay", "https://relay.example.com/pangdu-relay")
            .put("relayOnline", true)
            .toString()

        // Dual-NIC hotspot scenario: PC's primary NIC is office LAN 192.168.1.50,
        // but UDP packet arrived via Android Personal Hotspot subnet 192.168.43.88.
        val parsed = LanBeaconDiscovery.parseBeacon(beaconJson, sourceAddress = "192.168.43.88")
        assertNotNull(parsed)
        assertEquals("192.168.43.88", parsed!!.host)
        assertEquals("192.168.1.50", parsed.altHost)
        assertEquals(21120, parsed.port)
        assertTrue(parsed.relayOnline)
        assertEquals("https://relay.example.com/pangdu-relay", parsed.relay)
        assertNotNull(parsed.deviceCode)
        assertTrue(parsed.toComputer().isTunnel)

        // Reject malformed or non-tunnel beacons and Clash fake-IPs
        assertNull(LanBeaconDiscovery.parseBeacon("{\"type\":\"other\"}", "192.168.43.88"))
        assertNull(LanBeaconDiscovery.parseBeacon(beaconJson.replace("\"tunnel\"", "\"ssh\""), "192.168.43.88"))
        assertFalse(LanBeaconDiscovery.isUsableLanIpv4("198.18.0.1"))
        assertFalse(LanBeaconDiscovery.isUsableLanIpv4("127.0.0.1"))
        assertTrue(LanBeaconDiscovery.isUsableLanIpv4("192.168.43.88"))
        assertTrue(LanBeaconDiscovery.isUsableLanIpv4("192.168.137.1"))

        // Real UDP loopback probe -> beacon reply round-trip
        val responder = java.net.DatagramSocket(0, java.net.InetAddress.getByName("127.0.0.1"))
        responder.soTimeout = 3000
        val worker = Thread {
            try {
                val buf = ByteArray(256)
                val pkt = java.net.DatagramPacket(buf, buf.size)
                responder.receive(pkt)
                val req = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8).trim()
                if (req == LanBeaconDiscovery.PROBE_PAYLOAD) {
                    val reply = beaconJson.toByteArray(Charsets.UTF_8)
                    responder.send(java.net.DatagramPacket(reply, reply.size, pkt.address, pkt.port))
                }
            } catch (_: Exception) {
            } finally {
                responder.close()
            }
        }
        worker.start()
        try {
            val found = LanBeaconDiscovery.probeOnce(
                port = responder.localPort,
                targets = listOf(java.net.InetAddress.getByName("127.0.0.1")),
                timeoutMs = 1500
            )
            assertEquals(1, found.size)
            assertEquals("MyLaptop", found.first().name)
            assertEquals("192.168.1.50", found.first().host)
            assertEquals(fp, found.first().fingerprint)
        } finally {
            responder.close()
            worker.join(2000)
        }
    }

    @Test
    fun kotlinToWindowsE2eeExecWorkspaceFsAndFastDesktopInterop() {
        val root = findRepoEngineeringRoot()
        assumeTrue("Windows LinkChecks.exe required for interop", root != null)
        val checksExe = File(root!!, "pc/pangdu-link/build/LinkChecks.exe")
        val proc = ProcessBuilder(checksExe.absolutePath, "--serve-interop").start()
        try {
            val stdout = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
            val info = JSONObject(stdout.readLine() ?: error("Interop server gave no ready JSON"))
            val port = info.getInt("port")
            val fp = info.getString("fingerprint")
            val invite = info.getString("invite")
            val proof = ephemeralPhoneProof()

            val socket = Socket("127.0.0.1", port)
            val connected = TunnelClient.connectOverSocket(socket, "127.0.0.1", fp, "loopback-e2ee")
            connected.session.use { session ->
                // 1. Pair ephemeral phone over E2EE stream
                val dummyPc = Computer(
                    name = "InteropPC", host = "192.0.2.10", user = "tester", port = port,
                    fingerprint = fp, mode = Computer.MODE_TUNNEL
                )
                session.openStream("pair-phone").use { s ->
                    proof.exchange(
                        s.inputStream,
                        { line -> s.outputStream.write(line.toByteArray(Charsets.UTF_8)); s.outputStream.flush() },
                        dummyPc,
                        invite
                    )
                }

                // 2. Fetch workspace + discovered agents + permissions
                session.openStream("workspace").use { s ->
                    val ws = JSONObject(BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8)).readLine()!!)
                    assertTrue(ws.getBoolean("ok"))
                    assertTrue(ws.getBoolean("aiEnabled"))
                    assertTrue(ws.getString("remoteEngine") in setOf("native-60fps-p2p", "pangdu-stream-v1"))
                    assertTrue(ws.has("relayPool") && ws.has("commander"))
                    // Supports both personal full-freedom build ("free"/"full") and open-source safe-default build ("smart"/"workspace")
                    assertTrue(ws.getString("aiPermissionMode") in setOf("free", "smart"))
                    assertTrue(ws.getString("agentPermissionMode") in setOf("full", "workspace"))
                    assertTrue(ws.getJSONArray("agents").length() >= 1)
                }

                // 3. Execute real PowerShell command on Windows over E2EE tunnel
                session.openStream("exec").use { s ->
                    val req = JSONObject().put("command", "Write-Output 'KOTLIN_TO_WIN_PS_OK'").put("shell", "powershell").toString() + "\n"
                    s.outputStream.write(req.toByteArray(Charsets.UTF_8))
                    s.outputStream.flush()
                    val res = JSONObject(BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8)).readLine()!!)
                    assertTrue(res.getBoolean("ok"))
                    assertEquals(0, res.getInt("exitCode"))
                    assertTrue(res.getString("stdout").contains("KOTLIN_TO_WIN_PS_OK"))
                }

                // 4. Zero-JPEG enforcement: legacy fast-desktop stream must close immediately, while Commander state succeeds
                session.openStream("fast-desktop").use { s ->
                    val probe = ByteArray(8)
                    assertTrue(s.inputStream.read(probe) <= 0)
                }
                session.openStream("agent-live").use { s ->
                    val req = JSONObject().put("action", "commander_state").toString() + "\n"
                    s.outputStream.write(req.toByteArray(Charsets.UTF_8))
                    s.outputStream.flush()
                    val res = JSONObject(BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8)).readLine()!!)
                    assertTrue(res.getBoolean("ok"))
                    assertTrue(res.has("config") && res.has("messages"))
                }
            }
            proc.outputStream.write("quit\n".toByteArray(Charsets.UTF_8))
            proc.outputStream.flush()
        } finally {
            proc.destroyForcibly()
        }
    }

    @Test
    fun kotlinToWindowsUnattendedPasswordScreenshotAndLiveAgentInterop() {
        val root = findRepoEngineeringRoot()
        assumeTrue("Windows LinkChecks.exe required for interop", root != null)
        val checksExe = File(root!!, "pc/pangdu-link/build/LinkChecks.exe")
        val proc = ProcessBuilder(checksExe.absolutePath, "--serve-interop").start()
        try {
            val stdout = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
            val info = JSONObject(stdout.readLine() ?: error("Interop server gave no ready JSON"))
            val port = info.getInt("port")
            val fp = info.getString("fingerprint")
            val devCode = info.getString("deviceCode")
            val pw = info.getString("accessPassword")
            assertEquals(9, devCode.length)
            assertTrue(TunnelCrypto.accessHash(devCode, pw).length == 64)

            val proof = ephemeralPhoneProof()

            // 1. Wrong password must fail cleanly
            assertThrows(Exception::class.java) {
                TunnelClient.connectUnattended("127.0.0.1:$port", "wrongpw123", "", proof, allowLoopbackRelay = true)
            }

            // 2. Correct password succeeds with ZERO PC clicks and auto-enrolls RSA proof
            val (connected, bookmark) = TunnelClient.connectUnattended(
                targetRaw = "127.0.0.1:$port",
                passwordRaw = pw,
                relayUrl = "http://127.0.0.1:18766",
                proof = proof,
                allowLoopbackRelay = true
            )
            assertEquals(fp, bookmark.fingerprint)
            assertEquals(proof.id, bookmark.pairedPhone)

            connected.session.use { session ->
                // 3. One-shot AI screenshot returns valid JPEG
                session.openStream("screenshot").use { s ->
                    s.outputStream.write("{\"monitor\":0,\"maxWidth\":800}\n".toByteArray(Charsets.UTF_8))
                    s.outputStream.flush()
                    val res = JSONObject(BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8)).readLine()!!)
                    assertTrue(res.getBoolean("ok"))
                    assertTrue(res.getInt("width") > 0)
                    val jpeg = java.util.Base64.getDecoder().decode(res.getString("dataBase64"))
                    assertTrue(jpeg.size > 200)
                    assertEquals(0xFF.toByte(), jpeg[0])
                    assertEquals(0xD8.toByte(), jpeg[1])
                }

                // 4. Persistent Live Agent Terminal: start -> list -> attach snapshot -> kill
                var liveId = ""
                session.openStream("agent-live").use { s ->
                    val req = JSONObject()
                        .put("action", "start")
                        .put("agent", "powershell")
                        .put("prompt", "Write-Output 'KOTLIN_LIVE_AGENT_OK'")
                        .put("stream", false)
                        .toString() + "\n"
                    s.outputStream.write(req.toByteArray(Charsets.UTF_8))
                    s.outputStream.flush()
                    val res = JSONObject(BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8)).readLine()!!)
                    assertTrue(res.getBoolean("ok"))
                    liveId = res.getJSONObject("session").getString("id")
                    assertTrue(liveId.isNotEmpty())
                }
                session.openStream("agent-live").use { s ->
                    s.outputStream.write("{\"action\":\"list\"}\n".toByteArray(Charsets.UTF_8))
                    s.outputStream.flush()
                    val line = BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8)).readLine()!!
                    assertTrue(line.contains(liveId))
                }
                session.openStream("agent-live").use { s ->
                    val req = JSONObject().put("action", "kill").put("id", liveId).toString() + "\n"
                    s.outputStream.write(req.toByteArray(Charsets.UTF_8))
                    s.outputStream.flush()
                    val res = JSONObject(BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8)).readLine()!!)
                    assertTrue(res.getBoolean("ok"))
                }
            }

            proc.outputStream.write("quit\n".toByteArray(Charsets.UTF_8))
            proc.outputStream.flush()
        } finally {
            proc.destroyForcibly()
        }
    }

    private fun derToP1363(der: ByteArray): ByteArray {
        require(der[0] == 0x30.toByte())
        var idx = 2
        if ((der[1].toInt() and 0x80) != 0) idx += (der[1].toInt() and 0x7F)
        require(der[idx++] == 0x02.toByte())
        val rLen = der[idx++].toInt() and 0xFF
        val rBytes = der.copyOfRange(idx, idx + rLen)
        idx += rLen
        require(der[idx++] == 0x02.toByte())
        val sLen = der[idx++].toInt() and 0xFF
        val sBytes = der.copyOfRange(idx, idx + sLen)
        val out = ByteArray(64)
        copyFixed32(rBytes, out, 0)
        copyFixed32(sBytes, out, 32)
        return out
    }

    private fun copyFixed32(src: ByteArray, dst: ByteArray, dstOff: Int) {
        var off = 0
        var len = src.size
        while (len > 32 && src[off] == 0.toByte()) {
            off++
            len--
        }
        require(len in 1..32)
        System.arraycopy(src, off, dst, dstOff + (32 - len), len)
    }
}
