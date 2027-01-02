package com.quasslabs.kidlock

import org.json.JSONException
import org.json.JSONObject
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * A signed request from the parent's computer (see [Remote]). Whoever carries it, such as the server on the
 * home network, cannot change it, use it twice, or send it to another device.
 *
 * Kept free of Android types so it can be unit tested. tools/remote.py makes these requests.
 */
data class RemoteRequest(val id: Long, val action: Action, val secret: ByteArray?) {
    enum class Action(val text: String, val needsSecret: Boolean) {
        /** Removes the device's own screen lock, so it opens with a swipe. */
        UNLOCK("unlock", false),
        SET_SCREEN_PIN("set-pin", true),
        SET_KIDLOCK_PIN("set-kidlock-pin", true),
        DEBUGGING("debugging", false),

        /** Does nothing, except that older requests, used or not, are worthless from then on. */
        CANCEL("cancel", false),
    }

    sealed interface Checked {
        class Good(val request: RemoteRequest) : Checked

        /** [id] is null unless the signature was right. With [later], the same request may still turn out good. */
        class Bad(val why: String, val id: Long? = null, val later: Boolean = false) : Checked
    }

    companion object {
        /** Signed along with the body, so a signature made for anything else is worth nothing here. */
        private const val PURPOSE = "KidLock remote v1\n"
        const val MAX_LIFE_MS = 24 * 60 * 60_000L

        /**
         * Exactly what tools/remote.py writes. A JSON parser only sees what was signed: deeply nested rubbish
         * from a stranger could make it run out of stack and take KidLock down.
         */
        private val ENVELOPE = Regex("""\{"body": ?"([A-Za-z0-9+/=]+)", ?"sig": ?"([A-Za-z0-9+/=]+)"\}\s*""")

        /** A P-256 public key in X.509 form, as base64. Null when it is not one. */
        fun publicKey(text: String): PublicKey? = try {
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(text)))
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }

        /**
         * [lastId] is the newest request already carried out on this [device], and [newestId] the newest good one
         * it has seen. A newer request replaces an older one, so that one is no longer good.
         */
        fun check(envelope: String, key: PublicKey, device: String, lastId: Long, newestId: Long, now: Long): Checked {
            val (body, sig) = ENVELOPE.matchEntire(envelope)?.destructured ?: return Checked.Bad("not a request")
            return verified(body, sig, key) { read(it, device, lastId, newestId, now) }
        }

        private fun verified(bodyText: String, sigText: String, key: PublicKey, read: (JSONObject) -> Checked): Checked = try {
            val body = Base64.getDecoder().decode(bodyText)
            val signed = Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(PURPOSE.toByteArray())
                update(body)
                verify(Base64.getDecoder().decode(sigText))
            }
            // Nothing in the body is looked at before this.
            if (signed) read(JSONObject(body.decodeToString())) else Checked.Bad("the signature is wrong")
        } catch (e: JSONException) {
            Checked.Bad("not a request")
        } catch (e: IllegalArgumentException) { // not base64
            Checked.Bad("not a request")
        } catch (e: GeneralSecurityException) { // a malformed signature
            Checked.Bad("the signature is wrong")
        }

        private fun read(body: JSONObject, device: String, lastId: Long, newestId: Long, now: Long): Checked {
            val id = body.getLong("id")
            val expires = body.getLong("expires")
            val action = Action.entries.firstOrNull { it.text == body.getString("action") }
            val secret = body.optString("secret").takeIf { it.isNotEmpty() }?.let { Base64.getDecoder().decode(it) }
            return when {
                // No id, because it says nothing about the requests for this device.
                body.getString("device") != device -> Checked.Bad("it is for another device")
                id <= lastId -> Checked.Bad("it was used before", id)
                id < newestId -> Checked.Bad("a newer request replaced it", id)
                expires <= now -> Checked.Bad("it is too old", id)
                expires - now > MAX_LIFE_MS -> Checked.Bad("the clock of this device or of the computer is wrong", id, later = true)
                action == null -> Checked.Bad("this KidLock does not know that request", id)
                action.needsSecret && secret == null -> Checked.Bad("the PIN is missing", id)
                else -> Checked.Good(RemoteRequest(id, action, secret))
            }
        }

        private val PIN = Regex("[0-9]{4,16}")

        fun isPin(text: String) = PIN.matches(text)
    }
}
