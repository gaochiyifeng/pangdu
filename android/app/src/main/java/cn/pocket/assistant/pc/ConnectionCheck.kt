package cn.pocket.assistant.pc

/** One explicit check for one chosen bookmark. A successful earlier check never authorizes a login. */
internal object ConnectionCheck {
    enum class State { ADDRESS, NEW_IDENTITY, CHANGED_IDENTITY, SIGN_IN, PAIRING, LOGIN_OK, PAIRED, UNREACHABLE }

    data class Result(val state: State, val title: String, val detail: String, val address: String? = null) {
        val mayLogin get() = state == State.ADDRESS
        val complete get() = state == State.LOGIN_OK || state == State.PAIRED
    }

    fun identity(pc: Computer, received: String, route: String?): Result {
        if (pc.fingerprint.isEmpty()) return Result(State.NEW_IDENTITY, "还需核对身份",
            "已收到电脑指纹。请关闭检查，先核对电脑身份。未发送登录信息。", route)
        if (received != pc.fingerprint) return Result(State.CHANGED_IDENTITY, "电脑身份已变化",
            "已拒绝连接。请在电脑助手核对完整指纹，确认原因前不要重新配对。", route)
        return Result(State.ADDRESS, if (pc.isTunnel) "免配置地址与指纹已核对" else "SSH 地址和指纹已核对",
            if (!pc.isTunnel && pc.user.isBlank()) "请先在「编辑电脑」填写 Windows 用户名。"
            else if (pc.isTunnel) "免配置加密连接无需密码，可直接验证配对状态。"
            else "还没有登录。可单独核对这台电脑的登录与配对状态。", route)
    }

    fun checkIdentity(pc: Computer, client: PcTerminal): Result {
        if (pc.isTunnel) {
            val reviewOnly = pc.copy(fingerprint = "", pairedPhone = "", routePolicy = Computer.ROUTE_DIRECT)
            return try {
                client.connect(reviewOnly, null)
                Result(State.UNREACHABLE, "无法核对电脑身份", "请在电脑助手的「直连与中继」确认同网直连已开启。")
            } catch (review: IdentityReview) {
                identity(pc, review.actual, client.presentedAt)
            } catch (error: Exception) {
                if (pc.relay.isNotBlank() && pc.pairedPhone.isNotBlank()) {
                    Result(State.ADDRESS, "同网未直达，可走加密中继", "可直接点下方验证按钮经加密中继核对配对。", pc.relay)
                } else {
                    Result(State.UNREACHABLE, "还没连到电脑", pcError(error))
                }
            }
        }
        // Force JSch's established first-use stop at the host key. Supply neither a password nor a key.
        val reviewOnly = pc.copy(fingerprint = "", pairedPhone = "", user = "identity-check")
        return try {
            client.connect(reviewOnly, null)
            Result(State.UNREACHABLE, "无法核对电脑身份", "请在电脑助手刷新连接检查。")
        } catch (review: IdentityReview) {
            identity(pc, review.actual, client.presentedAt)
        } catch (error: Exception) {
            Result(State.UNREACHABLE, "还没连到电脑", pcError(error))
        }
    }

    fun checkLogin(pc: Computer, client: PcTerminal, password: ByteArray?, key: Boolean): Result {
        var connectedAt: String? = null
        return try {
            if (pc.isTunnel) {
                require(pc.fingerprint.isNotBlank() && pc.pairedPhone.isNotBlank())
                val proof = PairingKey.get(pc.id, false)
                if (proof.id != pc.pairedPhone) return Result(State.PAIRING, "手机身份不匹配",
                    "请检查已保存的电脑和手机配对记录。未发起新的配对。")
                val address = client.connect(pc, null, null, proof = proof)
                connectedAt = address
                PairingKey.exchange(client, pc, proof)
                val routeText = client.routeKind ?: address
                return Result(State.PAIRED, "免配置加密连接与配对均已验证",
                    "当前线路：$routeText。无需 OpenSSH 或密码，可直接用电脑 AI、文件和终端。", address)
            }
            require(pc.fingerprint.isNotBlank() && pc.user.isNotBlank() && key == (password == null))
            val identity = if (key) PhoneKey.get(pc.id) else null
            val address = client.connect(pc, password, identity)
            connectedAt = address
            if (pc.pairedPhone.isEmpty()) return Result(State.LOGIN_OK, "SSH 登录成功",
                "终端可以登录。使用托管 AI 和文件互传前，请先配对手机。", address)
            val proof = PairingKey.get(pc.id, false)
            if (proof.id != pc.pairedPhone) return Result(State.PAIRING, "手机身份不匹配",
                "请检查已保存的电脑和手机配对记录。未发起新的配对。", address)
            PairingKey.exchange(client, pc, proof)
            Result(State.PAIRED, "SSH 登录和手机配对均已验证",
                "检查已断开。用电脑 AI 前先开启托管，传文件前打开电脑的「文件互传」。", address)
        } catch (review: IdentityReview) {
            identity(pc, review.actual, client.presentedAt)
        } catch (e: PairingRejected) {
            Result(State.PAIRING, "连接成功，配对未通过", e.hint, connectedAt)
        } catch (e: Exception) {
            if (connectedAt != null) Result(State.PAIRING, "连接成功，未完成配对核对",
                "请打开电脑的「直连与中继」或「连接检查」核对助手状态。", connectedAt)
            else Result(State.SIGN_IN, "连接未通过", pcError(e), client.presentedAt)
        } finally {
            password?.fill(0)
        }
    }
}
