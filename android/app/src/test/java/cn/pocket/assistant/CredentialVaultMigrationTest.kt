package cn.pocket.assistant

import android.content.SharedPreferences
import cn.pocket.assistant.stream.PhoneMirrorService
import cn.pocket.assistant.updates.PortalAccountSession
import cn.pocket.assistant.updates.PortalAccountStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CredentialVaultMigrationTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("pangdu-vault-migration-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun portalAccountMigratesLegacyPlaintextToEncryptedVaultAndDeletesPlaintext() {
        val prefs = MapPrefs()
        val vaultFile = File(tempDir, "portal-account-vault.bin")
        val cipher = AesGcmKeyVaultCipher.random()

        // Simulate pre-upgrade plaintext SharedPreferences
        prefs.edit()
            .putString("base_url", "https://portal.example.com/pangdu")
            .putString("access", "eyJhbGciOiJIUzI1NiJ9.legacyAccessSecret")
            .putString("refresh", "rt_legacyRefreshSecret987654")
            .putString("user_id", "usr_upgrade_42")
            .putString("email", "member@example.com")
            .putString("nickname", "Upgrader")
            .putString("role", "admin")
            .putString("release_track", "beta")
            .commit()

        val store = PortalAccountStore(prefs, CredentialVault(AtomicFileVaultStorage(vaultFile), cipher))
        val migrated = store.load()

        // 1. Session fully preserved across upgrade
        assertTrue(migrated.isSignedIn)
        assertEquals("https://portal.example.com/pangdu", migrated.portalBaseUrl)
        assertEquals("eyJhbGciOiJIUzI1NiJ9.legacyAccessSecret", migrated.accessToken)
        assertEquals("rt_legacyRefreshSecret987654", migrated.refreshToken)
        assertEquals("usr_upgrade_42", migrated.userId)
        assertEquals("member@example.com", migrated.email)
        assertEquals("beta", migrated.releaseTrack)

        // 2. Legacy plaintext tokens MUST be wiped from SharedPreferences
        assertFalse(prefs.contains("access"))
        assertFalse(prefs.contains("refresh"))
        assertFalse(prefs.contains("user_id"))
        assertFalse(prefs.contains("email"))
        assertEquals("https://portal.example.com/pangdu", prefs.getString("base_url", ""))

        // 3. On-disk vault bytes must be encrypted (zero plaintext token leakage)
        assertTrue(vaultFile.isFile)
        val rawDisk = vaultFile.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(rawDisk.contains("legacyAccessSecret"))
        assertFalse(rawDisk.contains("legacyRefreshSecret987654"))
        assertFalse(rawDisk.contains("member@example.com"))

        // 4. Cold restart with new PortalAccountStore instance reloads decrypted session
        val restarted = PortalAccountStore(prefs, CredentialVault(AtomicFileVaultStorage(vaultFile), cipher)).load()
        assertEquals(migrated, restarted)

        // 5. Logout wipes encrypted auth credentials while keeping portalBaseUrl
        store.clearAuthKeepBaseUrl()
        val afterLogout = store.load()
        assertFalse(afterLogout.isSignedIn)
        assertEquals("", afterLogout.accessToken)
        assertEquals("", afterLogout.refreshToken)
        assertEquals("https://portal.example.com/pangdu", afterLogout.portalBaseUrl)
        assertFalse(prefs.contains("access"))
        assertFalse(prefs.contains("refresh"))
    }

    @Test
    fun portalAccountSaveWritesEncryptedOnlyAndRejectsTamperedVaultSafely() {
        val prefs = MapPrefs()
        val vaultFile = File(tempDir, "portal-tamper.bin")
        val cipher = AesGcmKeyVaultCipher.random()
        val store = PortalAccountStore(prefs, CredentialVault(AtomicFileVaultStorage(vaultFile), cipher))

        store.save(
            PortalAccountSession(
                portalBaseUrl = "https://portal.example.com/pangdu/",
                accessToken = "acc_secret_xyz",
                refreshToken = "ref_secret_abc",
                userId = "usr_9",
                email = "sec@example.com",
                nickname = "Sec",
                role = "user",
                releaseTrack = "stable",
            )
        )
        assertFalse(prefs.contains("access"))
        assertFalse(prefs.contains("refresh"))
        val rawDisk = vaultFile.readBytes()
        assertFalse(rawDisk.toString(Charsets.ISO_8859_1).contains("acc_secret_xyz"))

        // Tamper ciphertext -> load fails safely to signed-out without crashing
        rawDisk[rawDisk.lastIndex] = (rawDisk[rawDisk.lastIndex].toInt() xor 0xFF).toByte()
        vaultFile.writeBytes(rawDisk)
        val recovered = PortalAccountStore(prefs, CredentialVault(AtomicFileVaultStorage(vaultFile), cipher)).load()
        assertFalse(recovered.isSignedIn)
        assertEquals("https://portal.example.com/pangdu", recovered.portalBaseUrl)
    }

    @Test
    fun phoneMirrorMigratesLegacyPasswordAndRotatesInsideEncryptedVault() {
        val prefs = MapPrefs()
        val vaultFile = File(tempDir, "phone-mirror-vault.bin")
        val cipher = AesGcmKeyVaultCipher.random()

        // Simulate legacy plaintext mirror password before upgrade
        prefs.edit()
            .putString("phone_device_code", "789456123")
            .putString("phone_password", "old9pw")
            .commit()

        val credStore = PhoneMirrorService.Companion.PhoneMirrorCredentialStore(
            prefs,
            CredentialVault(AtomicFileVaultStorage(vaultFile), cipher),
        )
        val (code, pw) = credStore.ensureCredentials()
        assertEquals("789456123", code)
        assertEquals("old9pw", pw)

        // Legacy plaintext password MUST be deleted from SharedPreferences
        assertFalse(prefs.contains("phone_password"))
        assertFalse(prefs.contains("phone_device_code"))

        // On-disk vault must not contain plaintext password
        assertTrue(vaultFile.isFile)
        assertFalse(vaultFile.readBytes().toString(Charsets.ISO_8859_1).contains("old9pw"))

        // Cold restart reloads encrypted credentials
        val restarted = PhoneMirrorService.Companion.PhoneMirrorCredentialStore(
            prefs,
            CredentialVault(AtomicFileVaultStorage(vaultFile), cipher),
        )
        assertEquals("789456123" to "old9pw", restarted.ensureCredentials())

        // Password rotation updates encrypted vault, preserves device code, leaves zero plaintext
        val rotated = restarted.regeneratePassword()
        assertTrue(rotated.length >= 8)
        assertNotEquals("old9pw", rotated)
        assertEquals("789456123" to rotated, restarted.ensureCredentials())
        assertFalse(prefs.contains("phone_password"))
        assertFalse(vaultFile.readBytes().toString(Charsets.ISO_8859_1).contains(rotated))
    }

    private class MapPrefs : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true; pending.clear() }
            override fun commit(): Boolean {
                if (clearAll) map.clear()
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
