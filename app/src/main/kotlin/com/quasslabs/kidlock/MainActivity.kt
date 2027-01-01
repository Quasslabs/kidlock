package com.quasslabs.kidlock

import android.Manifest
import android.app.Dialog
import android.app.TimePickerDialog
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import java.util.Calendar
import kotlin.concurrent.thread

/**
 * Three states:
 *  - not Device Owner: show the ADB setup command
 *  - Device Owner, PIN set, settings locked: show the kid launcher plus a PIN-gated settings button
 *  - Device Owner, no PIN yet or settings unlocked: show parent settings
 */
class MainActivity : AppCompatActivity() {

    private lateinit var notOwnerSection: View
    private lateinit var launcherSection: View
    private lateinit var settingsSection: View
    private lateinit var appGrid: ExpandedGridView
    private lateinit var noAppsText: TextView
    private lateinit var pausedText: TextView
    private lateinit var pauseButton: Button
    private var launcherAdapter: AppGridAdapter? = null
    private lateinit var appChecks: LinearLayout
    private lateinit var modeTotal: RadioButton
    private lateinit var modeLight: RadioButton
    private lateinit var debugSwitch: SwitchCompat
    private lateinit var installSwitch: SwitchCompat
    private lateinit var adbSwitch: SwitchCompat
    private lateinit var homeSwitch: SwitchCompat
    private lateinit var powerSwitch: SwitchCompat
    private lateinit var levelLittle: RadioButton
    private lateinit var levelBig: RadioButton
    private lateinit var levelFree: RadioButton
    private lateinit var curfewSwitch: SwitchCompat
    private lateinit var biometricSwitch: SwitchCompat
    private lateinit var screenLockSwitch: SwitchCompat
    private lateinit var photoSwitch: SwitchCompat
    private lateinit var hour24Switch: SwitchCompat
    private lateinit var pinField: EditText
    private lateinit var pinConfirmField: EditText
    private lateinit var launcherSearch: EditText
    private lateinit var appSearch: EditText

    private val checkBoxes = mutableMapOf<String, CheckBox>()
    private var settingsUnlocked = false

    /** Whether the KidLock PIN, and not a face or the device's own unlock, opened Parent settings. */
    private var openedWithPin = false

    /** The open "Open an app", time or "Remove Device Owner" dialog. Closes with Parent settings. */
    private var parentDialog: Dialog? = null

    /** The curfew times on screen, in minutes after midnight, by preference key. Saved by Apply. */
    private val curfewTimes = mutableMapOf<String, Int>()

    // What Parent settings showed when it was opened, so Apply can tell the parent's edits apart
    // from changes a computer made over ADB in the meantime.
    private var shownBlockDebugging = true
    private var shownAdbControl = false
    private var shownAllowed: Set<String> = emptySet()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        notOwnerSection = findViewById(R.id.notOwnerSection)
        launcherSection = findViewById(R.id.launcherSection)
        settingsSection = findViewById(R.id.settingsSection)
        appGrid = findViewById(R.id.appGrid)
        noAppsText = findViewById(R.id.noAppsText)
        appGrid.setOnItemClickListener { _, _, position, _ ->
            launcherAdapter?.let { LockActivity.start(this, it.getItem(position).packageName) }
        }
        appChecks = findViewById(R.id.appChecks)
        modeTotal = findViewById(R.id.modeTotal)
        modeLight = findViewById(R.id.modeLight)
        debugSwitch = findViewById(R.id.debugSwitch)
        installSwitch = findViewById(R.id.installSwitch)
        adbSwitch = findViewById(R.id.adbSwitch)
        // While ADB control is on, the debugging block is not enforced, so its switch is greyed out.
        adbSwitch.setOnCheckedChangeListener { _, checked -> debugSwitch.isEnabled = !checked }
        homeSwitch = findViewById(R.id.homeSwitch)
        powerSwitch = findViewById(R.id.powerSwitch)
        levelLittle = findViewById(R.id.levelLittle)
        levelBig = findViewById(R.id.levelBig)
        levelFree = findViewById(R.id.levelFree)
        curfewSwitch = findViewById(R.id.curfewSwitch)
        biometricSwitch = findViewById(R.id.biometricSwitch)
        screenLockSwitch = findViewById(R.id.screenLockSwitch)
        photoSwitch = findViewById(R.id.photoSwitch)
        hour24Switch = findViewById(R.id.hour24Switch)
        photoSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked && !UnlockCamera.hasPermission(this)) requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA_REQUEST)
        }
        findViewById<Button>(R.id.unlockLogButton).setOnClickListener { showUnlockLog() }
        findViewById<Button>(R.id.addFaceButton).setOnClickListener { withPin { askForNewFace() } }
        findViewById<Button>(R.id.removeFaceButton).setOnClickListener { withPin { pickFaceToRemove() } }
        CURFEW_BUTTONS.forEach { (key, id) -> findViewById<Button>(id).setOnClickListener { pickCurfewTime(key) } }
        pinField = findViewById(R.id.pinField)
        pinConfirmField = findViewById(R.id.pinConfirmField)
        launcherSearch = findViewById(R.id.launcherSearch)
        appSearch = findViewById(R.id.appSearch)
        launcherSearch.onTextChanged { launcherAdapter?.filter(it) }
        appSearch.onTextChanged { filter(checkBoxes, it) }

        findViewById<TextView>(R.id.adbCommand).text =
            "adb shell dpm set-device-owner $packageName/.AdminReceiver"

        findViewById<Button>(R.id.settingsButton).setOnClickListener {
            ParentUnlock.prompt(this, "Parent settings") {
                settingsUnlocked = true
                openedWithPin = KidLock.answeredWithPin
                render()
            }
        }
        findViewById<Button>(R.id.applyButton).setOnClickListener { apply() }
        findViewById<Button>(R.id.openAppButton).setOnClickListener { pickAppToOpen() }
        pausedText = findViewById(R.id.pausedText)
        pauseButton = findViewById(R.id.pauseButton)
        pauseButton.setOnClickListener { if (KidLock.isPaused(this)) togglePause() else withPin { togglePause() } }

        // As the home screen, Back has nowhere to go; in parent settings it closes them.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    settingsUnlocked -> { settingsUnlocked = false; render() }
                    KidLock.isHomeScreen(this@MainActivity) -> Unit
                    else -> finish()
                }
            }
        })
        findViewById<Button>(R.id.remoteOffButton).setOnClickListener {
            withPin {
                thread {
                    Remote.turnOff(applicationContext) // waits for a check that is running
                    runOnUiThread { toast("Recovery from a computer is off"); renderRemote() }
                }
            }
        }
        findViewById<Button>(R.id.removeOwnerButton).setOnClickListener {
            // Without a PIN there is nothing to protect yet, and setup must stay easy to undo.
            if (KidLock.hasPin(this)) withPin { confirmRemoveOwner() } else confirmRemoveOwner()
        }
    }

    override fun onResume() {
        super.onResume()
        inFront = true
        if (Bedtime.isLocked(this)) {
            settingsUnlocked = false
            launcherSection.visibility = View.GONE
            settingsSection.visibility = View.GONE
            Bedtime.refresh(this)
            return
        }
        // Reached while a session is still running (for example the home intent after an allowed app
        // exits): show the session screen instead of the launcher, so the session cannot be sidestepped.
        // sessionEnding covers the moment after Done, before Android has finished leaving lock task mode.
        val ending = KidLock.sessionEnding
        KidLock.sessionEnding = false
        if (!ending && KidLock.inSession(this)) {
            LockActivity.bringToFront(this)
            return
        }
        render()
    }

    override fun onStop() {
        super.onStop()
        settingsUnlocked = false
        openedWithPin = false
        launcherSection.removeCallbacks(retryLockHome)
        parentDialog?.dismiss()
    }

    private fun render() {
        val owner = KidLock.isDeviceOwner(this)
        val hasPin = KidLock.hasPin(this)
        val showLauncher = owner && hasPin && !settingsUnlocked
        val showSettings = owner && (!hasPin || settingsUnlocked)

        notOwnerSection.visibility = if (owner) View.GONE else View.VISIBLE
        launcherSection.visibility = if (showLauncher) View.VISIBLE else View.GONE
        settingsSection.visibility = if (showSettings) View.VISIBLE else View.GONE

        // Keeps Parent settings and the unlock log out of the Recents preview.
        if (showSettings) window.addFlags(LayoutParams.FLAG_SECURE) else window.clearFlags(LayoutParams.FLAG_SECURE)
        if (showLauncher) lockHome() else unlockHome()
        if (showLauncher) renderLauncher()
        if (showSettings) renderSettings()
    }

    private var inFront = false
    private val retryLockHome = Runnable { if (inFront && !settingsUnlocked) lockHome() }

    override fun onPause() {
        inFront = false
        super.onPause()
    }

    private fun lockHome() {
        launcherSection.removeCallbacks(retryLockHome)
        if (KidLock.inSession(this)) {
            // Done was pressed but Android has not ended the session yet (see KidLock.ensureSessionEnds).
            // Taking over its lock here would hide that, so wait for it.
            launcherSection.postDelayed(retryLockHome, 300)
            return
        }
        if (!KidLock.locksHome(this) || !KidLock.dpm(this).isLockTaskPermitted(packageName)) return unlockHome()
        KidLock.setHomeLocked(this, true)
        if (KidLock.isLocked(this)) return
        try {
            startLockTask()
        } catch (e: IllegalArgumentException) {
            // Android refuses while another screen is still closing on top of this one.
            launcherSection.postDelayed(retryLockHome, 300)
        }
    }

    /** Parent settings needs the device open, for "Open an app" and Android's permission questions. */
    private fun unlockHome() {
        if (!KidLock.isLocked(this) || KidLock.inSession(this)) return
        stopLockTask()
        // Android can ignore that after KidLock's process has died (see KidLock.ensureSessionEnds).
        launcherSection.postDelayed({ if (inFront && settingsUnlocked) KidLock.forceUnlock(this) }, 1000)
    }

    private fun renderLauncher() {
        val adapter = AppGridAdapter(this, KidLock.allowedApps(this))
        launcherAdapter = adapter
        appGrid.adapter = adapter
        noAppsText.visibility = if (adapter.count == 0) View.VISIBLE else View.GONE
        pausedText.visibility = if (KidLock.isPaused(this)) View.VISIBLE else View.GONE
        adapter.filter(launcherSearch.text.toString())
    }

    private fun renderSettings() {
        val prefs = KidLock.prefs(this)
        pauseButton.text = if (KidLock.isPaused(this)) {
            "Resume KidLock"
        } else {
            "Pause KidLock (the device works normally until you resume)"
        }
        when (KidLock.mode(this)) {
            Mode.TOTAL -> modeTotal.isChecked = true
            Mode.LIGHT -> modeLight.isChecked = true
        }
        shownBlockDebugging = prefs.getBoolean(KidLock.KEY_BLOCK_DEBUGGING, true)
        shownAdbControl = KidLock.adbControl(this)
        debugSwitch.isChecked = shownBlockDebugging
        installSwitch.isChecked = KidLock.blocksInstalls(this)
        adbSwitch.isChecked = shownAdbControl
        debugSwitch.isEnabled = !shownAdbControl
        homeSwitch.isChecked = KidLock.isHomeScreen(this)
        powerSwitch.isChecked = prefs.getBoolean(KidLock.KEY_POWER_EXIT, true)
        curfewSwitch.isChecked = Bedtime.isEnabled(this)
        val schedule = Bedtime.schedule(this)
        curfewTimes[Bedtime.KEY_SCHOOL_START] = schedule.schoolNight.start
        curfewTimes[Bedtime.KEY_SCHOOL_END] = schedule.schoolNight.end
        curfewTimes[Bedtime.KEY_WEEKEND_START] = schedule.weekend.start
        curfewTimes[Bedtime.KEY_WEEKEND_END] = schedule.weekend.end
        renderCurfewTimes()
        biometricSwitch.isChecked = ParentUnlock.isEnabled(this)
        // Stays usable while on, so a parent can always turn it off.
        biometricSwitch.isEnabled = ParentUnlock.isAvailable(this) || biometricSwitch.isChecked
        findViewById<View>(R.id.biometricUnavailable).visibility =
            if (ParentUnlock.isAvailable(this)) View.GONE else View.VISIBLE
        screenLockSwitch.isChecked = prefs.getBoolean(KidLock.KEY_SCREEN_LOCK, false)
        screenLockSwitch.isEnabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        hour24Switch.isChecked = Bedtime.uses24Hour(this)
        renderRemote()
        renderFaces()
        photoSwitch.isEnabled = UnlockCamera.hasFrontCamera(this)
        photoSwitch.isChecked = UnlockLog.photosEnabled(this) && UnlockCamera.hasPermission(this)
        when (KidLock.kidLevel(this)) {
            KidLevel.LITTLE -> levelLittle.isChecked = true
            KidLevel.BIG -> levelBig.isChecked = true
            KidLevel.FREE -> levelFree.isChecked = true
        }

        appChecks.removeAllViews()
        checkBoxes.clear()
        val allowed = KidLock.allowedPackages(this)
        // Allowed apps first, so the current setup is visible without scrolling through everything.
        for (app in KidLock.launchableApps(this).sortedBy { it.packageName !in allowed }) {
            val box = CheckBox(this).apply {
                text = app.label
                isChecked = app.packageName in allowed
            }
            checkBoxes[app.packageName] = box
            appChecks.addView(box)
        }
        shownAllowed = allowed intersect checkBoxes.keys
        filter(checkBoxes, appSearch.text.toString())
    }

    private fun renderCurfewTimes() = CURFEW_BUTTONS.forEach { (key, id) ->
        val minutes = curfewTimes.getValue(key)
        val time = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, minutes / 60)
            set(Calendar.MINUTE, minutes % 60)
        }
        findViewById<Button>(id).text = Bedtime.timeText(this, time.timeInMillis)
    }

    private fun pickCurfewTime(key: String) {
        val current = curfewTimes.getValue(key)
        parentDialog = TimePickerDialog(this, { _, hour, minute ->
            curfewTimes[key] = hour * 60 + minute
            renderCurfewTimes()
        }, current / 60, current % 60, hour24Switch.isChecked).apply { show() }
    }

    /** Hides every view whose label does not contain [query]. */
    private fun filter(views: Map<String, TextView>, query: String) {
        val q = query.trim()
        views.values.forEach {
            it.visibility = if (it.text.contains(q, ignoreCase = true)) View.VISIBLE else View.GONE
        }
    }

    private fun EditText.onTextChanged(action: (String) -> Unit) = addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = action(s.toString())
    })

    /** True while a parent is in Parent settings, or during setup before the first PIN. */
    private fun mayChangeSettings() = settingsUnlocked || !KidLock.hasPin(this)

    private fun apply() {
        if (!mayChangeSettings()) return
        val pin = pinField.text.toString()
        val confirm = pinConfirmField.text.toString()
        when {
            pin.isEmpty() && !KidLock.hasPin(this) -> return toast("Set a PIN first")
            pin.isNotEmpty() && pin.length < 4 -> return toast("PIN must be at least 4 digits")
            pin != confirm -> return toast("PINs do not match")
        }

        val hours = Curfew.Schedule(
            schoolNight = Curfew.Hours(curfewTimes.getValue(Bedtime.KEY_SCHOOL_START), curfewTimes.getValue(Bedtime.KEY_SCHOOL_END)),
            weekend = Curfew.Hours(curfewTimes.getValue(Bedtime.KEY_WEEKEND_START), curfewTimes.getValue(Bedtime.KEY_WEEKEND_END)),
        )
        // Any change of hours counts, because the same start and end time means no curfew at all.
        val movesCurfew = Bedtime.isEnabled(this) && hours != Bedtime.schedule(this)
        val weakens = movesCurfew || pin.isNotEmpty() || (adbSwitch.isChecked && !KidLock.adbControl(this)) ||
            (biometricSwitch.isChecked && !ParentUnlock.isEnabled(this)) ||
            (!debugSwitch.isChecked && shownBlockDebugging) || (!curfewSwitch.isChecked && Bedtime.isEnabled(this)) ||
            (!homeSwitch.isChecked && KidLock.isHomeScreen(this)) || (!installSwitch.isChecked && KidLock.blocksInstalls(this))
        if (weakens && KidLock.hasPin(this) && !openedWithPin) return withPin { apply() }
        if (pin.isNotEmpty() && !KidLock.setPin(this, pin)) return toast("The PIN could not be saved. Storage may be full.")
        KidLock.setMode(this, if (modeLight.isChecked) Mode.LIGHT else Mode.TOTAL)
        KidLock.setKidLevel(this, when {
            levelFree.isChecked -> KidLevel.FREE
            levelBig.isChecked -> KidLevel.BIG
            else -> KidLevel.LITTLE
        })
        val selected = checkBoxes.filterValues { it.isChecked }.keys
        // A computer may have changed these over ADB while this screen was open, so only what the
        // parent changed here overwrites what is stored (see SettingsMerge).
        synchronized(KidLock) {
            val prefs = KidLock.prefs(this)
            // As before, Apply drops entries for apps that are gone or have no home-screen icon.
            val installed = KidLock.launchableApps(this).map { it.packageName }.toSet()
            val curfewBefore = Bedtime.isEnabled(this) to Bedtime.schedule(this)
            prefs.edit()
                .putBoolean(KidLock.KEY_BLOCK_DEBUGGING, SettingsMerge.switch(
                    shownBlockDebugging, debugSwitch.isChecked, prefs.getBoolean(KidLock.KEY_BLOCK_DEBUGGING, true)))
                .putBoolean(KidLock.KEY_BLOCK_INSTALLS, installSwitch.isChecked)
                .putBoolean(KidLock.KEY_ADB_CONTROL, SettingsMerge.switch(
                    shownAdbControl, adbSwitch.isChecked, KidLock.adbControl(this)))
                .putBoolean(KidLock.KEY_HOME_SCREEN, homeSwitch.isChecked)
                .putBoolean(KidLock.KEY_POWER_EXIT, powerSwitch.isChecked)
                .putBoolean(KidLock.KEY_SCREEN_LOCK, screenLockSwitch.isChecked)
                .putBoolean(ParentUnlock.KEY_BIOMETRIC, biometricSwitch.isChecked)
                .putBoolean(UnlockLog.KEY_PHOTOS, photoSwitch.isChecked && UnlockCamera.hasPermission(this))
                .putBoolean(Bedtime.KEY_24_HOUR, hour24Switch.isChecked)
                .putBoolean(Bedtime.KEY_ENABLED, curfewSwitch.isChecked)
                .apply { curfewTimes.forEach { (key, minutes) -> putInt(key, minutes) } }
                .putStringSet(KidLock.KEY_PACKAGES, HashSet(SettingsMerge.allowed(
                    shownAllowed, selected, KidLock.allowedPackages(this)
                ).filter { it in installed }))
                .commit()
            // New curfew settings start fresh, so a parent can also take back extra time given earlier.
            if (curfewBefore != Bedtime.isEnabled(this) to Bedtime.schedule(this)) {
                prefs.edit().remove(Bedtime.KEY_EXTRA_UNTIL).commit()
            }
        }
        Bedtime.refresh(this) // applies the policies, and starts curfew at once if it is already that late

        pinField.text.clear()
        pinConfirmField.text.clear()
        settingsUnlocked = false
        toast(if (KidLock.isPaused(this)) "Saved. Takes effect when you resume KidLock." else "Applied")
        render()
    }

    /**
     * Parent escape hatch: opens any app outside a locked session, so the parent can use the
     * Play Store or Settings without turning off the home screen. Home comes back to KidLock,
     * and leaving this screen re-locks Parent settings behind the PIN. The app is kept out of
     * Recents so the child cannot swipe back into it from the KidLock home screen.
     */
    private fun pickAppToOpen() {
        val apps = KidLock.launchableApps(this)
        parentDialog = AlertDialog.Builder(this)
            .setTitle("Open an app")
            .setItems(apps.map { it.label }.toTypedArray()) { _, which ->
                packageManager.getLaunchIntentForPackage(apps[which].packageName)?.let {
                    startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Pausing takes effect at once, without Apply, and keeps every setting for when KidLock resumes.
     * Settings are already behind the PIN, so no second prompt is needed. A PIN must exist first,
     * or anyone could resume or change settings while it is paused.
     */
    private fun togglePause() {
        if (!KidLock.hasPin(this)) return toast("Set a PIN first")
        if (!mayChangeSettings()) return
        val pause = !KidLock.isPaused(this)
        KidLock.setPaused(this, pause)
        settingsUnlocked = false
        // Resume cannot close apps opened while paused, so the parent has to.
        toast(if (pause) "KidLock paused" else "KidLock resumed. Close any apps opened while it was paused.")
        render()
    }

    private fun confirmRemoveOwner() {
        parentDialog = AlertDialog.Builder(this)
            .setTitle("Remove Device Owner?")
            .setMessage("This clears every restriction and app pinning. KidLock can then be uninstalled normally.")
            .setPositiveButton("Remove") { _, _ ->
                KidLock.releaseDeviceOwner(this)
                toast("Device Owner removed")
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun renderRemote() {
        findViewById<View>(R.id.remoteSection).visibility = if (Remote.isOn(this)) View.VISIBLE else View.GONE
    }

    private fun renderFaces() {
        val faces = FaceStore.load(this)
        findViewById<TextView>(R.id.facesText).text = when {
            !UnlockCamera.hasFrontCamera(this) -> "This device has no front camera."
            faces.isEmpty() -> "No faces saved."
            else -> faces.joinToString("\n") { "${it.name}: ${roleText(it.role)}" }
        }
        findViewById<Button>(R.id.addFaceButton).isEnabled = UnlockCamera.hasFrontCamera(this)
        findViewById<Button>(R.id.removeFaceButton).isEnabled = faces.isNotEmpty()
    }

    private fun roleText(role: FaceRole) = if (role == FaceRole.PARENT) "parent, unlocks" else "kid, never unlocks"

    /**
     * For changes that decide who gets in from now on, or that switch protection off. They take the PIN even
     * when a face opened Parent settings, so fooling the face check once never opens a lasting way in.
     */
    private fun withPin(action: () -> Unit) {
        if (!mayChangeSettings()) return
        if (!KidLock.hasPin(this)) return toast("Set a PIN first")
        if (openedWithPin) return action()
        KidLock.promptPin(this, "KidLock PIN") { if (mayChangeSettings()) { openedWithPin = true; action() } }
    }

    private fun askForNewFace() {
        if (!UnlockCamera.hasPermission(this)) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA_REQUEST)
            return
        }
        val name = EditText(this).apply { hint = "Name"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS }
        val parent = RadioButton(this).apply { id = View.generateViewId(); text = "Parent: this face unlocks everything" }
        val kid = RadioButton(this).apply { id = View.generateViewId(); text = "Kid: this face never unlocks. Helps tell a lookalike apart." }
        val roles = RadioGroup(this).apply { addView(parent); addView(kid); check(parent.id) }
        val side = (24 * resources.displayMetrics.density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(side, side / 3, side, 0)
            addView(name)
            addView(roles)
        }
        parentDialog = AlertDialog.Builder(this)
            .setTitle("Add a face")
            .setView(content)
            .setPositiveButton("Start camera") { _, _ ->
                val label = name.text.toString().trim()
                when {
                    label.isEmpty() -> toast("Enter a name")
                    FaceStore.load(this).any { it.name.equals(label, ignoreCase = true) } ->
                        toast("There is already a face named $label. Remove it first.")
                    else -> enrollFace(label, if (kid.isChecked) FaceRole.KID else FaceRole.PARENT)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun enrollFace(name: String, role: FaceRole) = FaceDialog.enroll(this, name, onDone = { samples, picture ->
        val new = SavedFace(name, role, samples)
        val others = FaceStore.load(this).filter { it.role != role }
        val alike = others.maxByOrNull { FaceMatch.likeness(new, it) }
        val likeness = alike?.let { FaceMatch.likeness(new, it) } ?: -1f
        val note = when {
            likeness >= FaceMatch.SURELY_SAME -> return@enroll toast("This is ${alike?.name}'s face. Not saved.")
            likeness >= FaceMatch.SAME_PERSON ->
                "\n\nThis face is a lot like ${alike?.name}'s. Test both: the parent may have to use the PIN more often."
            else -> ""
        }
        val view = LinearLayout(this).apply {
            val height = (resources.displayMetrics.heightPixels * 0.4f).toInt()
            addView(OvalPicture(context).also { it.picture = picture }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height))
        }
        parentDialog = AlertDialog.Builder(this)
            .setTitle("Save this face?")
            .setMessage("$name: ${roleText(role)}.$note")
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                if (mayChangeSettings()) {
                    toast(if (FaceStore.save(this, FaceStore.load(this) + new)) "Saved $name" else "Could not save. Storage may be full.")
                    renderFaces()
                }
            }
            .setNegativeButton("Discard", null)
            .show()
            .apply { window?.addFlags(LayoutParams.FLAG_SECURE) }
    }, onUnavailable = { toast("The camera is not available") })

    private fun pickFaceToRemove() {
        val faces = FaceStore.load(this)
        parentDialog = AlertDialog.Builder(this)
            .setTitle("Remove a face")
            .setItems(faces.map { "${it.name}: ${roleText(it.role)}" }.toTypedArray()) { _, which ->
                FaceStore.save(this, faces.filterIndexed { index, _ -> index != which })
                renderFaces()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showUnlockLog() {
        if (!mayChangeSettings()) return
        val entries = UnlockLog.entries(this)
        val list = ListView(this).apply { adapter = UnlockLogAdapter(this@MainActivity, entries) }
        list.setOnItemClickListener { _, _, position, _ ->
            UnlockLogAdapter.photo(this, entries[position], full = true)?.let { photo ->
                parentDialog?.dismiss()
                val view = ImageView(this).apply { setImageBitmap(photo); adjustViewBounds = true }
                parentDialog = AlertDialog.Builder(this).setView(view).setPositiveButton("Back") { _, _ -> showUnlockLog() }.show()
                    .apply { window?.addFlags(LayoutParams.FLAG_SECURE) }
            }
        }
        parentDialog = AlertDialog.Builder(this)
            .setTitle("Unlocks in curfew hours, last 90 days")
            .apply { if (entries.isEmpty()) setMessage("Nothing yet.") else setView(list) }
            .setPositiveButton("Close", null)
            .show()
            .apply { window?.addFlags(LayoutParams.FLAG_SECURE) }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAMERA_REQUEST && !UnlockCamera.hasPermission(this)) {
            photoSwitch.isChecked = false
            toast("KidLock needs the camera permission for photos and faces")
        }
    }

    private companion object {
        const val CAMERA_REQUEST = 1
        val CURFEW_BUTTONS = mapOf(
            Bedtime.KEY_SCHOOL_START to R.id.schoolStart,
            Bedtime.KEY_SCHOOL_END to R.id.schoolEnd,
            Bedtime.KEY_WEEKEND_START to R.id.weekendStart,
            Bedtime.KEY_WEEKEND_END to R.id.weekendEnd,
        )
    }
}
