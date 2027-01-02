package com.quasslabs.kidlock

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.quasslabs.kidlock.Pin.toHex
import java.security.SecureRandom

class KidLockApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // After a restart KidLock already runs before the first unlock, for Remote. Its settings and its log
        // cannot be read until then.
        if (Remote.isUserUnlocked(this)) {
            UnlockLog.prune(this)
        } else {
            registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = UnlockLog.prune(context)
            }, IntentFilter(Intent.ACTION_USER_UNLOCKED))
        }
        // During a session, turning the screen off and on brings up the session screen (Back to app /
        // Done), so there is always a way to the PIN even when the app ignores Back. A Device Owner
        // is exempt from Android's background activity start limits, so this works from a receiver.
        registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!Remote.isUserUnlocked(context)) return
                if (Bedtime.isLocked(context)) {
                    Bedtime.refresh(context)
                    return
                }
                if (KidLock.inSession(context) && KidLock.prefs(context).getBoolean(KidLock.KEY_POWER_EXIT, true)) {
                    LockActivity.bringToFront(context)
                }
            }
        }, IntentFilter(Intent.ACTION_SCREEN_ON))
    }
}

data class AllowedApp(val label: String, val packageName: String)

enum class Mode { TOTAL, LIGHT }

/** How a child moves between allowed apps inside a session. */
enum class KidLevel { LITTLE, BIG, FREE }

/** Shared policy, PIN, and preference helpers. */
object KidLock {
    /**
     * Set by Done just before stopLockTask(), so the home screen does not reopen the session screen
     * while Android is still leaving lock task mode. Cleared when the next session starts.
     */
    @Volatile var sessionEnding = false

    /**
     * True while KidLock holds the device in lock task mode: in a session, during curfew, or on a locked
     * "Pick an app". Screen pinning by the user (LOCK_TASK_MODE_PINNED) does not count.
     */
    fun isLocked(context: Context): Boolean =
        context.getSystemService(ActivityManager::class.java).lockTaskModeState == ActivityManager.LOCK_TASK_MODE_LOCKED

    /** True during a KidLock session, but not when only "Pick an app" is locked. */
    fun inSession(context: Context): Boolean = isLocked(context) && !prefs(context).getBoolean(KEY_HOME_LOCKED, false)

    /** Saved, not just remembered, because Android keeps the lock when KidLock's process dies. */
    fun setHomeLocked(context: Context, on: Boolean) = prefs(context).edit().putBoolean(KEY_HOME_LOCKED, on).apply()

    /**
     * With KidLock as the home screen, "Pick an app" is locked like a session. Being the home screen alone
     * is not enough: a tablet's taskbar, Recents and the notification shade all lead to other apps.
     */
    fun locksHome(context: Context) =
        isHomeScreen(context) && hasPin(context) && !isPaused(context) && isDeviceOwner(context)

    private const val PREFS = "kidlock"
    private const val KEY_PIN_HASH = "pin_hash"
    private const val KEY_PIN_SALT = "pin_salt"
    private const val KEY_PIN_FAILS = "pin_fails"
    private const val KEY_PIN_LOCKED_UNTIL = "pin_locked_until"
    private const val KEY_MODE = "mode"
    const val KEY_BLOCK_DEBUGGING = "block_debugging"
    const val KEY_BLOCK_INSTALLS = "block_outside_installs"
    const val KEY_ADB_CONTROL = "adb_control"
    const val KEY_HOME_SCREEN = "home_screen"
    const val KEY_POWER_EXIT = "power_exit"
    const val KEY_PAUSED = "paused"
    private const val KEY_HOME_LOCKED = "home_locked"
    const val KEY_SCREEN_LOCK = "screen_lock_in_session"
    private const val KEY_KID_LEVEL = "kid_level"
    const val KEY_PACKAGES = "packages"

    // UserManager.DISALLOW_SIM_GLOBALLY, added in API 35 (compileSdk here is 34).
    private const val DISALLOW_SIM_GLOBALLY = "no_sim_globally"

    /** On in both modes: the child must not be able to wipe the phone or sidestep the policy. */
    private val BASE_RESTRICTIONS = listOf(
        UserManager.DISALLOW_FACTORY_RESET,
        UserManager.DISALLOW_SAFE_BOOT,
        UserManager.DISALLOW_ADD_USER,
        UserManager.DISALLOW_CONFIG_DATE_TIME, // the PIN lockout uses the wall clock
    )

    /** Total lockdown only: the phone cannot be used as a phone. */
    private val TOTAL_RESTRICTIONS = buildList {
        add(UserManager.DISALLOW_OUTGOING_CALLS)
        add(UserManager.DISALLOW_SMS)
        add(UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS)
        if (Build.VERSION.SDK_INT >= 35) add(DISALLOW_SIM_GLOBALLY)
    }

    /** Every restriction KidLock may set, for pausing and for removing Device Owner. */
    private val ALL_RESTRICTIONS = BASE_RESTRICTIONS + TOTAL_RESTRICTIONS +
        UserManager.DISALLOW_DEBUGGING_FEATURES + UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES

    /** Whether apps may only come from an app store or a computer, not from a downloaded file or another app. */
    fun blocksInstalls(context: Context) = prefs(context).getBoolean(KEY_BLOCK_INSTALLS, true)

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun admin(context: Context) = ComponentName(context, AdminReceiver::class.java)

    fun dpm(context: Context): DevicePolicyManager =
        context.getSystemService(DevicePolicyManager::class.java)

    fun isDeviceOwner(context: Context) = dpm(context).isDeviceOwnerApp(context.packageName)

    fun mode(context: Context): Mode =
        runCatching { Mode.valueOf(prefs(context).getString(KEY_MODE, null) ?: "") }.getOrDefault(Mode.TOTAL)

    fun setMode(context: Context, mode: Mode) {
        prefs(context).edit().putString(KEY_MODE, mode.name).apply()
    }

    fun kidLevel(context: Context): KidLevel =
        runCatching { KidLevel.valueOf(prefs(context).getString(KEY_KID_LEVEL, null) ?: "") }.getOrDefault(KidLevel.LITTLE)

    fun setKidLevel(context: Context, level: KidLevel) {
        prefs(context).edit().putString(KEY_KID_LEVEL, level.name).apply()
    }

    /** The allowed apps that are installed, for the kid screens. */
    fun allowedApps(context: Context): List<AllowedApp> {
        val allowed = allowedPackages(context)
        return launcherApps(context) { it in allowed }
    }

    fun allowedPackages(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_PACKAGES, emptySet()) ?: emptySet()

    /**
     * Adds or removes one app from the allowlist. Returns false if nothing changed.
     * Synchronized on KidLock, like applyPolicies, because ADB calls arrive on binder threads.
     */
    @Synchronized
    fun setAllowed(context: Context, packageName: String, allowed: Boolean): Boolean {
        val current = allowedPackages(context)
        val next = if (allowed) current + packageName else current - packageName
        if (next == current) return false
        // Copy into a new set: SharedPreferences must not be handed back the set it returned.
        prefs(context).edit().putStringSet(KEY_PACKAGES, HashSet(next)).apply()
        return true
    }

    /**
     * Whether a computer connected over ADB may change KidLock's settings (see AdbControlProvider).
     * Off by default. While it is on, USB debugging stays allowed, because ADB is the only way in.
     */
    fun adbControl(context: Context) = prefs(context).getBoolean(KEY_ADB_CONTROL, false)

    /**
     * While paused, KidLock enforces nothing: every restriction is lifted, any running session ends,
     * and it stops being the home screen. It stays Device Owner and keeps every setting, so resuming
     * restores exactly what was there before.
     */
    fun isPaused(context: Context) = prefs(context).getBoolean(KEY_PAUSED, false)

    @Synchronized
    fun setPaused(context: Context, paused: Boolean) {
        prefs(context).edit().putBoolean(KEY_PAUSED, paused).commit()
        Bedtime.refresh(context) // also applies the policies
        if (!paused) lockHomeIfOpen(context)
    }

    /** Every app with a home-screen icon, except KidLock itself, sorted by name. */
    fun launchableApps(context: Context): List<AllowedApp> = launcherApps(context) { true }

    /** Launcher apps whose package passes [keep]. Filters before loading labels, which is the slow part. */
    private fun launcherApps(context: Context, keep: (String) -> Boolean): List<AllowedApp> {
        val pm = context.packageManager
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(home, 0)
            .filter { it.activityInfo.packageName != context.packageName && keep(it.activityInfo.packageName) }
            .map { AllowedApp(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    /**
     * Synchronized so a stale allowlist from one thread cannot land after a newer one.
     * With [keepRunningApps], a curfew that is just starting leaves the current allowlist in place, so
     * the running app is not closed yet. It never adds an app back once curfew has removed it.
     */
    @Synchronized
    fun applyPolicies(context: Context, keepRunningApps: Boolean = false) {
        if (!isDeviceOwner(context)) return
        val dpm = dpm(context)
        val admin = admin(context)
        val prefs = prefs(context)

        if (isPaused(context)) {
            ALL_RESTRICTIONS.forEach { dpm.clearUserRestriction(admin, it) }
            // An empty allowlist also makes Android end a running session.
            dpm.setLockTaskPackages(admin, emptyArray())
            setHomeScreen(context, false)
            return
        }

        BASE_RESTRICTIONS.forEach { dpm.addUserRestriction(admin, it) }
        val total = mode(context) == Mode.TOTAL
        TOTAL_RESTRICTIONS.forEach { setRestriction(dpm, admin, it, total) }
        val blockDebugging = prefs.getBoolean(KEY_BLOCK_DEBUGGING, true) && !adbControl(context)
        setRestriction(dpm, admin, UserManager.DISALLOW_DEBUGGING_FEATURES, blockDebugging)
        setRestriction(dpm, admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES, blocksInstalls(context))

        // KidLock itself must be allowlisted so LockActivity can be the root of the locked task.
        // During curfew nothing else is, which also makes Android close any allowed app still running.
        val allowed = when {
            !Bedtime.isLocked(context) -> allowedPackages(context)
            keepRunningApps -> dpm.getLockTaskPackages(admin).toSet()
            else -> emptySet()
        }
        val packages = allowed + context.packageName
        // Only when it changes: on Android 14+ this call also resets the features set below, which would
        // drop the lock screen for a moment.
        if (packages != dpm.getLockTaskPackages(admin).toSet()) dpm.setLockTaskPackages(admin, packages.toTypedArray())

        setHomeScreen(context, prefs.getBoolean(KEY_HOME_SCREEN, false))

        // No power menu, Home, or Recents inside a session. Home stays off even with KidLock as the
        // home screen: on gesture navigation the swipe-up is handled by the Pixel launcher's recents
        // screen, which freezes in lock task mode. The way out is the power button (see KidLockApp).
        // Must come after setLockTaskPackages: on Android 14+ that call resets the features to the default.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // Without the keyguard feature, Android skips the device's screen lock during a session.
            dpm.setLockTaskFeatures(
                admin,
                if (prefs.getBoolean(KEY_SCREEN_LOCK, false) || ParentUnlock.isEnabled(context) || locksHome(context)) {
                    DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD
                } else {
                    DevicePolicyManager.LOCK_TASK_FEATURE_NONE
                },
            )
        }

        // Android 13+ hides the "Bedtime in 5 minutes" message unless KidLock may post notifications.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && Bedtime.isEnabled(context)) {
            dpm.setPermissionGrantState(
                admin, context.packageName, Manifest.permission.POST_NOTIFICATIONS,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
            )
        }
    }

    /** Counts sessions, so a check scheduled for one session never touches the next. */
    @Volatile var sessionCount = 0
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Call right after stopLockTask() on Done. If the phone is still locked a second later, the stop
     * was ignored, so force the session to end. That happens when KidLock's process died while the
     * session screen was in front: Android keeps the dead, empty task as the root of the session and
     * ignores stop requests from the session screen that replaced it (and closes that screen).
     * The check runs here, not in the activity, because the activity may already be gone.
     */
    fun ensureSessionEnds(context: Context) {
        val app = context.applicationContext
        val session = sessionCount
        mainHandler.postDelayed({
            // Curfew may have started since Done was pressed, and its lock has to stay.
            if (session == sessionCount && inSession(app) && !Bedtime.isLocked(app)) {
                forceEndSession(app)
                // The home screen went away with the old process, so Android would show another launcher.
                lockHomeOnceUnlocked(app, session, 0)
            }
        }, 1000)
    }

    /**
     * Android can still be leaving lock task mode when [forceEndSession] returns, most of all on a slow
     * device, and [lockHomeIfOpen] does nothing until it has. So wait for it, up to 3 s.
     */
    private fun lockHomeOnceUnlocked(app: Context, session: Int, attempt: Int) {
        if (session != sessionCount) return
        if (isLocked(app) && attempt < 30) {
            mainHandler.postDelayed({ lockHomeOnceUnlocked(app, session, attempt + 1) }, 100)
        } else {
            lockHomeIfOpen(app)
        }
    }

    /**
     * Emptying the allowlist makes Android drop every locked task and leave lock task mode;
     * then the allowlist is restored.
     */
    fun forceUnlock(context: Context) {
        if (isLocked(context)) forceEndSession(context)
    }

    /** Puts the locked "Pick an app" in front when nothing holds the device, such as after Resume or an update. */
    fun lockHomeIfOpen(context: Context) {
        if (locksHome(context) && !isLocked(context) && !Bedtime.isLocked(context)) {
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    @Synchronized
    private fun forceEndSession(context: Context) {
        if (!isDeviceOwner(context)) return
        dpm(context).setLockTaskPackages(admin(context), emptyArray())
        applyPolicies(context)
    }

    fun isHomeScreen(context: Context) = prefs(context).getBoolean(KEY_HOME_SCREEN, false)

    /**
     * Makes KidLock the phone's home screen, so Home always returns to "Pick an app", where every
     * app starts locked. Recents still works between sessions; Android only disables it inside a
     * session (see the README limitations). Also stops the notification shade from
     * being pulled down, since its Settings gear would otherwise open the whole phone.
     * The HOME intent filter lives on a disabled alias, so a phone without this setting never
     * offers KidLock as a launcher.
     */
    private fun setHomeScreen(context: Context, on: Boolean) {
        val dpm = dpm(context)
        val admin = admin(context)
        val alias = ComponentName(context, HOME_ALIAS)
        context.packageManager.setComponentEnabledSetting(
            alias,
            if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )
        dpm.clearPackagePersistentPreferredActivities(admin, context.packageName)
        if (on) {
            val filter = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            dpm.addPersistentPreferredActivity(admin, filter, alias)
        }
        // Returns false (and does nothing) when the phone has a secure screen lock; Home still works.
        dpm.setStatusBarDisabled(admin, on)
    }

    private const val HOME_ALIAS = "com.quasslabs.kidlock.HomeAlias"

    private fun setRestriction(dpm: DevicePolicyManager, admin: ComponentName, key: String, on: Boolean) {
        if (on) dpm.addUserRestriction(admin, key) else dpm.clearUserRestriction(admin, key)
    }

    @Suppress("DEPRECATION") // clearDeviceOwnerApp is the only self-service way out for a hobby app.
    fun releaseDeviceOwner(context: Context) {
        val dpm = dpm(context)
        val admin = admin(context)
        Remote.turnOff(context)
        ALL_RESTRICTIONS.forEach { dpm.clearUserRestriction(admin, it) }
        dpm.setLockTaskPackages(admin, emptyArray())
        setHomeScreen(context, false)
        // A new setup must not start paused.
        prefs(context).edit().remove(KEY_HOME_SCREEN).remove(KEY_PAUSED).apply()
        dpm.clearDeviceOwnerApp(context.packageName)
    }

    fun hasPin(context: Context) = prefs(context).contains(KEY_PIN_HASH)

    /** False when it could not be saved. */
    fun setPin(context: Context, pin: String): Boolean {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }.toHex()
        val prefs = prefs(context)
        val before = prefs.getString(KEY_PIN_SALT, null) to prefs.getString(KEY_PIN_HASH, null)
        val saved = prefs.edit()
            .putString(KEY_PIN_SALT, salt)
            .putString(KEY_PIN_HASH, Pin.hash(salt, pin))
            .remove(KEY_PIN_FAILS)
            .remove(KEY_PIN_LOCKED_UNTIL)
            .commit()
        // Android keeps the new PIN in memory even when it could not be saved, so put the old one back.
        if (!saved) prefs.edit().putString(KEY_PIN_SALT, before.first).putString(KEY_PIN_HASH, before.second).apply()
        return saved
    }

    /** Milliseconds until another PIN attempt is allowed; 0 when not locked out. */
    fun pinLockoutRemaining(context: Context): Long =
        (prefs(context).getLong(KEY_PIN_LOCKED_UNTIL, 0) - System.currentTimeMillis()).coerceAtLeast(0)

    /**
     * Checks the PIN and records the attempt. After [Pin.FREE_TRIES] misses, each further miss
     * locks entry for 30s, doubling up to an hour, so a child cannot work through all PINs.
     */
    fun checkPin(context: Context, pin: String): Boolean {
        val p = prefs(context)
        if (pinLockoutRemaining(context) > 0) return false
        val salt = p.getString(KEY_PIN_SALT, null) ?: return false
        val stored = p.getString(KEY_PIN_HASH, null) ?: return false
        if (Pin.matches(salt, stored, pin)) {
            p.edit().remove(KEY_PIN_FAILS).remove(KEY_PIN_LOCKED_UNTIL).apply()
            return true
        }
        val fails = p.getInt(KEY_PIN_FAILS, 0) + 1
        val editor = p.edit().putInt(KEY_PIN_FAILS, fails)
        val lockout = Pin.lockoutMs(fails)
        if (lockout > 0) editor.putLong(KEY_PIN_LOCKED_UNTIL, System.currentTimeMillis() + lockout)
        editor.apply()
        return false
    }

    /** [promptPin], unless [activity] has closed in the meantime. */
    fun promptPinIfOpen(activity: Activity, title: String, onSuccess: () -> Unit) {
        if (!activity.isFinishing && !activity.isDestroyed) promptPin(activity, title, onSuccess)
    }

    /** True only while the action after a right PIN runs, so that action can tell the PIN from a face. */
    var answeredWithPin = false
        private set

    /** Shows a PIN prompt and runs [onSuccess] only when the PIN matches. */
    fun promptPin(activity: Activity, title: String, onSuccess: () -> Unit) {
        val wait = pinLockoutRemaining(activity)
        if (wait > 0) {
            Toast.makeText(activity, "Too many tries. Wait ${(wait + 999) / 1000}s.", Toast.LENGTH_SHORT).show()
            return
        }
        val side = (24 * activity.resources.displayMetrics.density).toInt()
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "PIN"
            setPaddingRelative(side / 2, paddingTop, paddingEnd, paddingBottom) // text inset from the underline
        }
        // Line the field up with the dialog title instead of the dialog's edge.
        val container = FrameLayout(activity).apply {
            setPadding(side, side / 3, side, 0)
            addView(input)
        }
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(container)
            .setPositiveButton("OK") { _, _ ->
                if (checkPin(activity, input.text.toString())) {
                    FaceDialog.recordTry(activity, passed = true)
                    UnlockLog.record(activity, title, "KidLock PIN", withPhoto = true)
                    answeredWithPin = true
                    onSuccess()
                    answeredWithPin = false
                } else {
                    UnlockLog.record(activity, "Wrong PIN: $title", "KidLock PIN", withPhoto = true)
                    Toast.makeText(activity, "Wrong PIN", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
