package com.quasslabs.kidlock

import android.app.admin.DeviceAdminService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.RemoteException
import android.os.UserManager
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import com.quasslabs.kidlock.Pin.toHex
import org.json.JSONObject
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.MGF1ParameterSpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/**
 * Recovery from the parent's computer: removes or replaces a forgotten screen lock or KidLock PIN. Off until
 * that computer sets it up over ADB (see AdbControlProvider), which is when it hands over its public key.
 * Only requests signed with the private key, which stays on the computer, are carried out. Answers are signed
 * by this device in turn, so nobody else can claim that something was done.
 *
 * The KidLock Updates app does the networking, because KidLock has no network access of its own. It only
 * carries text, so neither it nor the server has to be trusted.
 *
 * Everything here is kept in device protected storage, so it also works after a restart, before anyone has
 * unlocked the device. That is exactly when a forgotten PIN is in the way.
 */
object Remote {
    private const val TAG = "Remote"
    private const val KEY_SERVER = "server"
    private const val KEY_PUBLIC = "public_key"
    private const val KEY_DEVICE = "device"
    private const val KEY_LAST_ID = "last_id"
    private const val KEY_LAST_RESULT = "last_result"
    private const val KEY_NEWEST_ID = "newest_id"
    private const val KEY_TOKEN = "screen_lock_token"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val SECRETS_KEY = "remote-secrets"
    private const val ANSWERS_KEY = "remote-answers"
    private const val ANSWER_PURPOSE = "KidLock answer v1\n"
    private val carrier = Uri.parse("content://com.quasslabs.kidlock.updates.remote")

    /** What was last told to the server, so that a waiting or refused request is not reported every time. */
    @Volatile private var reported = ""

    private enum class ScreenLock { WAITING, NEVER, NOT_NOW }

    /** How Android took the last request for the right to reset the screen lock, while it is not granted. */
    @Volatile private var screenLock = ScreenLock.NOT_NOW

    private fun prefs(context: Context): SharedPreferences =
        context.createDeviceProtectedStorageContext().getSharedPreferences("remote", Context.MODE_PRIVATE)

    fun isOn(context: Context) = prefs(context).contains(KEY_PUBLIC)

    /** False after a restart until someone unlocks the device. KidLock's own settings cannot be read then. */
    fun isUserUnlocked(context: Context) = context.getSystemService(UserManager::class.java).isUserUnlocked

    /** [arg] is the address of the folder with the requests, a space, and the computer's public key. */
    @Synchronized
    fun setUp(context: Context, arg: String): String {
        val parts = arg.split(" ").filter { it.isNotEmpty() }
        if (parts.size != 2) return "error: give the address and the public key"
        if (!KidLock.isDeviceOwner(context)) return "error: KidLock is not Device Owner"
        if (RemoteRequest.publicKey(parts[1]) == null) return "error: that is not a P-256 public key"
        val address = parts[0].trimEnd('/') + "/"
        val answer = carry(context, "check-address", address, null)
        if (answer != "ok") return "error: ${answer ?: "the KidLock Updates app is missing or too old"}"
        // Everything starts anew, so that setting it up again cures whatever was wrong. Requests made before are for
        // the old device name, and so worth nothing.
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        store.deleteEntry(SECRETS_KEY)
        store.deleteEntry(ANSWERS_KEY)
        val saved = prefs(context).edit()
            .putString(KEY_SERVER, address)
            .putString(KEY_PUBLIC, parts[1])
            .putString(KEY_DEVICE, random(8).toHex())
            .remove(KEY_LAST_ID).remove(KEY_LAST_RESULT).remove(KEY_NEWEST_ID)
            .commit()
        if (!saved) return "error: the storage is full"
        prepareScreenLock(context)
        RemoteService.wake()
        return status(context)
    }

    @Synchronized
    fun turnOff(context: Context) {
        if (KidLock.isDeviceOwner(context)) KidLock.dpm(context).clearResetPasswordToken(KidLock.admin(context))
        prefs(context).edit().remove(KEY_SERVER).remove(KEY_PUBLIC).remove(KEY_TOKEN).commit()
        screenLock = ScreenLock.NOT_NOW
    }

    fun status(context: Context): String {
        if (!isOn(context)) return "remote=off"
        val prefs = prefs(context)
        val key = Base64.getEncoder().encodeToString(secretsKey().certificate.publicKey.encoded)
        val answerKey = Base64.getEncoder().encodeToString(answersKey().certificate.publicKey.encoded)
        return "remote=on; server=${prefs.getString(KEY_SERVER, null)}; device=${prefs.getString(KEY_DEVICE, null)}; " +
            "screen_lock=${screenLockState(context)}; key=$key; answer_key=$answerKey"
    }

    private fun screenLockState(context: Context) = when {
        canResetScreenLock(context) -> "ready"
        screenLock == ScreenLock.WAITING -> "waiting for one normal unlock"
        screenLock == ScreenLock.NEVER -> "not possible on this device until a factory reset"
        else -> "not ready, Android refused for now"
    }

    /** The token has to be known here as well as active, or Android's "yes" is worth nothing. */
    private fun canResetScreenLock(context: Context) =
        prefs(context).contains(KEY_TOKEN) && KidLock.isDeviceOwner(context) && KidLock.dpm(context).isResetPasswordTokenActive(KidLock.admin(context))

    /**
     * Asks Android for the right to replace the screen lock. Android grants it at once when there is no
     * screen lock, and otherwise the next time someone unlocks the device the normal way. It lasts after that,
     * whoever changes the PIN. One that is not granted yet is forgotten in a restart, so ask each time.
     *
     * Android refuses for good when the device was set up before it had a Device Owner: it then destroys
     * what this needs, and only a factory reset brings it back.
     */
    @Synchronized
    fun prepareScreenLock(context: Context) {
        if (!isOn(context) || !KidLock.isDeviceOwner(context) || canResetScreenLock(context)) return
        val token = random(32)
        screenLock = ScreenLock.NOT_NOW
        // Saved before Android gets it: it can be active at once, and a token nobody knows would be useless.
        if (!prefs(context).edit().putString(KEY_TOKEN, Base64.getEncoder().encodeToString(token)).commit()) return
        try {
            if (KidLock.dpm(context).setResetPasswordToken(KidLock.admin(context), token)) screenLock = ScreenLock.WAITING
        } catch (e: RuntimeException) { // refused by Android, for example on a device without a secure lock screen
            Log.w(TAG, "No right to reset the screen lock", e)
            // Only this refusal is for good. Nobody should reset a device over any other.
            if (e is SecurityException && e.message.orEmpty().contains("Escrow token is disabled")) screenLock = ScreenLock.NEVER
        }
        if (screenLock != ScreenLock.WAITING) prefs(context).edit().remove(KEY_TOKEN).commit()
    }

    /**
     * Fetches a request and carries it out. Blocks, so never call it on the main thread. The lock is not held
     * while it waits for the server, so a slow one never holds up the settings.
     */
    fun poll(context: Context) {
        val prefs = prefs(context)
        val address = (prefs.getString(KEY_SERVER, null) ?: return) + prefs.getString(KEY_DEVICE, null)
        val envelope = carry(context, "fetch", address, null)
        if (envelope.isNullOrBlank()) return
        val (id, result) = handle(context, envelope) ?: return
        val report = JSONObject().put("id", id ?: JSONObject.NULL).put("result", result).toString()
        if (report + envelope == reported) return
        Log.i(TAG, result)
        if (carry(context, "report", address, sign(report)) == "ok") reported = report + envelope
    }

    /** The id, when the signature was right, and what came of it. Null when recovery was turned off meanwhile. */
    @Synchronized
    private fun handle(context: Context, envelope: String): Pair<Long?, String>? {
        val prefs = prefs(context)
        val key = prefs.getString(KEY_PUBLIC, null)?.let { RemoteRequest.publicKey(it) } ?: return null
        val lastId = prefs.getLong(KEY_LAST_ID, 0)
        val newestId = prefs.getLong(KEY_NEWEST_ID, 0)
        val checked = RemoteRequest.check(
            envelope, key, prefs.getString(KEY_DEVICE, null).orEmpty(), lastId, newestId, System.currentTimeMillis())
        val id = when (checked) {
            is RemoteRequest.Checked.Bad -> checked.id
            is RemoteRequest.Checked.Good -> checked.request.id
        }
        // Only from a good one: after a request from a computer whose clock is years ahead, every later one would look old.
        if (checked is RemoteRequest.Checked.Good && checked.request.id > newestId) {
            prefs.edit().putLong(KEY_NEWEST_ID, checked.request.id).commit()
        }
        return when (checked) {
            is RemoteRequest.Checked.Good -> id to carryOut(context, checked.request)
            // Still there after it was done, for example because the answer got lost: tell again what came of it.
            is RemoteRequest.Checked.Bad ->
                id to (prefs.getString(KEY_LAST_RESULT, null).takeIf { id != null && id == lastId }
                    ?: "${if (checked.later) "later" else "refused"}: ${checked.why}")
        }
    }

    private fun carryOut(context: Context, request: RemoteRequest): String {
        if (request.action == RemoteRequest.Action.CANCEL) {
            return "done: nothing is waiting any more".also { finish(context, request.id, it) }
        }
        val forScreenLock = request.action == RemoteRequest.Action.UNLOCK || request.action == RemoteRequest.Action.SET_SCREEN_PIN
        // These leave the request unused, so it is tried again until it runs out.
        if (!KidLock.isDeviceOwner(context)) return "later: KidLock is not Device Owner"
        if (forScreenLock && !canResetScreenLock(context)) {
            if (screenLock == ScreenLock.NOT_NOW) prepareScreenLock(context)
            when {
                canResetScreenLock(context) -> Unit
                screenLock == ScreenLock.NEVER -> return "refused: Android does not allow it on this device until a factory reset"
                screenLock == ScreenLock.WAITING -> return "later: the device has to be unlocked once the normal way first"
                else -> return "later: Android does not allow it right now"
            }
        }
        if (!forScreenLock && !isUserUnlocked(context)) return "later: the device was restarted, so unlock its screen first"
        val pin = request.secret?.let {
            val text = decrypt(it) ?: return "refused: this device cannot read the PIN; set it up again"
            if (RemoteRequest.isPin(text)) text else return "refused: the PIN is not 4 to 16 digits"
        }
        // Noted first: a request that fails halfway is never run twice.
        if (!finish(context, request.id, "failed: KidLock was stopped halfway; look at the device")) return "later: the storage is full"
        val result = try {
            when (request.action) {
                RemoteRequest.Action.UNLOCK -> resetScreenLock(context, "", "done: the screen lock is off; swipe to open")
                RemoteRequest.Action.SET_SCREEN_PIN -> resetScreenLock(context, pin.orEmpty(), "done: the screen lock has the new PIN")
                RemoteRequest.Action.SET_KIDLOCK_PIN ->
                    if (KidLock.setPin(context, pin.orEmpty())) "done: KidLock has the new PIN" else "failed: the storage is full"
                RemoteRequest.Action.DEBUGGING -> allowDebugging(context)
                RemoteRequest.Action.CANCEL -> error("handled above")
            }
        } catch (e: RuntimeException) { // refused by Android
            Log.e(TAG, "${request.action} failed", e)
            "failed: Android refused it (${e.javaClass.simpleName})"
        }
        finish(context, request.id, result)
        return result
    }

    private fun finish(context: Context, id: Long, result: String): Boolean {
        val prefs = prefs(context)
        val before = prefs.getLong(KEY_LAST_ID, 0) to prefs.getString(KEY_LAST_RESULT, null)
        if (prefs.edit().putLong(KEY_LAST_ID, id).putString(KEY_LAST_RESULT, result).commit()) return true
        // Android keeps the new values in memory even when they could not be saved.
        prefs.edit().putLong(KEY_LAST_ID, before.first).putString(KEY_LAST_RESULT, before.second).apply()
        return false
    }

    private fun resetScreenLock(context: Context, pin: String, done: String): String {
        val token = Base64.getDecoder().decode(prefs(context).getString(KEY_TOKEN, null).orEmpty())
        val ok = KidLock.dpm(context).resetPasswordWithToken(KidLock.admin(context), pin, token, 0)
        return if (ok) done else "failed: Android did not accept it"
    }

    /** ADB control too, because without it KidLock would switch debugging off again. */
    private fun allowDebugging(context: Context): String {
        KidLock.prefs(context).edit().putBoolean(KidLock.KEY_ADB_CONTROL, true).commit()
        KidLock.applyPolicies(context)
        val dpm = KidLock.dpm(context)
        dpm.setGlobalSetting(KidLock.admin(context), Settings.Global.ADB_ENABLED, "1")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                dpm.setGlobalSetting(KidLock.admin(context), "adb_wifi_enabled", "1")
            } catch (e: SecurityException) { // not every Android version lets a Device Owner do this
                return "done: USB debugging is on, but not wireless debugging"
            }
            // On a Wi-Fi network it does not know yet, Android asks on the screen and switches it off meanwhile.
            Thread.sleep(2_000)
            if (Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) != 1) {
                return "done: USB debugging is on; wireless debugging needs a tap on the device"
            }
        }
        return "done: debugging and ADB control are on"
    }

    /** One call to the KidLock Updates app. Null when it is not there. */
    private fun carry(context: Context, method: String, address: String, text: String?): String? = try {
        // "Unstable", or Android would close KidLock along with the other app, for example when that is updated.
        context.contentResolver.acquireUnstableContentProviderClient(carrier)?.use { client ->
            client.call(method, address, text?.let { Bundle().apply { putString("text", it) } })?.getString("result")
        }
    } catch (e: RemoteException) {
        null
    } catch (e: RuntimeException) { // no permission, because it is signed with another key
        Log.w(TAG, "KidLock Updates did not answer", e)
        null
    }

    private fun random(size: Int) = ByteArray(size).also { SecureRandom().nextBytes(it) }

    /** The key pair PINs are encrypted to, so they cannot be read on the way. The private half never leaves the device. */
    @Synchronized
    private fun secretsKey(): KeyStore.PrivateKeyEntry {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (!store.containsAlias(SECRETS_KEY)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, KEYSTORE).run {
                initialize(
                    KeyGenParameterSpec.Builder(SECRETS_KEY, KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(2048)
                        .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                        .build(),
                )
                generateKeyPair()
            }
        }
        return store.getEntry(SECRETS_KEY, null) as KeyStore.PrivateKeyEntry
    }

    /** The key pair answers are signed with. */
    @Synchronized
    private fun answersKey(): KeyStore.PrivateKeyEntry {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (!store.containsAlias(ANSWERS_KEY)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE).run {
                initialize(
                    KeyGenParameterSpec.Builder(ANSWERS_KEY, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .build(),
                )
                generateKeyPair()
            }
        }
        return store.getEntry(ANSWERS_KEY, null) as KeyStore.PrivateKeyEntry
    }

    private fun sign(report: String): String {
        val body = report.toByteArray()
        val sig = Signature.getInstance("SHA256withECDSA").run {
            initSign(answersKey().privateKey)
            update(ANSWER_PURPOSE.toByteArray())
            update(body)
            sign()
        }
        return Base64.getEncoder().run { JSONObject().put("body", encodeToString(body)).put("sig", encodeToString(sig)).toString() }
    }

    private fun decrypt(secret: ByteArray): String? = try {
        Cipher.getInstance("RSA/ECB/OAEPPadding").run {
            // SHA-1 only inside MGF1, which is the one choice every Android version supports.
            init(Cipher.DECRYPT_MODE, secretsKey().privateKey, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT))
            doFinal(secret).decodeToString()
        }
    } catch (e: GeneralSecurityException) {
        Log.w(TAG, "PIN not readable", e)
        null
    } catch (e: RuntimeException) { // how Android's key store reports its own faults
        Log.w(TAG, "PIN not readable", e)
        null
    }
}

/**
 * Android keeps this running for as long as KidLock is Device Owner, also after a restart before the first
 * unlock. While the screen is on, it looks for a request every [EVERY_MS].
 */
class RemoteService : DeviceAdminService() {
    private val thread = HandlerThread("remote").apply { start() }
    private val handler by lazy { Handler(thread.looper) }

    private val look = object : Runnable {
        override fun run() {
            if (!Remote.isOn(this@RemoteService)) return
            try {
                Remote.poll(this@RemoteService)
            } catch (e: Exception) { // nothing here may take KidLock and its lock down, key store faults included
                Log.e("Remote", "Check failed", e)
            }
            handler.removeCallbacks(this)
            if (getSystemService(PowerManager::class.java).isInteractive) handler.postDelayed(this, EVERY_MS)
        }
    }

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = lookNow()
    }

    override fun onCreate() {
        super.onCreate()
        running = this
        registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_ON))
        handler.post { Remote.prepareScreenLock(this) }
        lookNow()
    }

    override fun onDestroy() {
        running = null
        unregisterReceiver(screen)
        thread.quitSafely()
        super.onDestroy()
    }

    private fun lookNow() {
        handler.removeCallbacks(look)
        handler.post(look)
    }

    companion object {
        private const val EVERY_MS = 20_000L
        @Volatile private var running: RemoteService? = null

        /** Starts looking at once, after setup. */
        fun wake() = running?.lookNow()
    }
}
