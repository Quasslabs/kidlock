# KidLock

![KidLock](docs/banner.svg)

An Android Device Owner app that turns a spare phone into a locked-down device for a child. It does two jobs:

1. **Pins approved apps** (any installed app you tick, such as YouTube Kids or Netflix) in lock task mode, so the child cannot leave the app. Holding **Done** for a few seconds, then entering the PIN, ends the session.
2. **Takes away the phone part of the phone**, in **Total lockdown** mode: no calls, no texts, no SIM. Wi-Fi keeps working, because the streaming apps need it.

It can also set a [curfew](#curfew), and recognize a parent's [face](#face-check) instead of asking for the PIN.

Kotlin, standard Views, `androidx.appcompat`, and OpenCV for the face check. No network code, no analytics. minSdk 26, targetSdk 34.

**Privacy:** KidLock has no network code; nothing leaves the phone. It does not request the internet permission, sends no data anywhere, and keeps its settings, the salted PIN hash and the unlock log in the app's private storage on the device. The camera is used only for the optional [face check](#face-check) and [unlock log](#unlock-log) photos. Saved faces and photos stay on the device. With the device's own unlock, KidLock only gets a yes or no from Android.

## Two modes

KidLock ships with **Total lockdown** as the default. **Light** is one tap away in Parent settings. If neither fits, there is also a no-install option below.

| | Total lockdown (default) | Light |
|---|---|---|
| Pinned app sessions with PIN exit | Yes | Yes |
| Factory reset, safe mode, new users, clock changes | Blocked | Blocked |
| Developer options and USB debugging | Blocked (switchable) | Blocked (switchable) |
| Outgoing calls | Blocked | Allowed |
| Text messages | Blocked | Allowed |
| SIM cards and eSIM (Android 15+) | Blocked | Allowed |
| Mobile network settings | Locked | Allowed |
| Emergency calls | Still work | Still work |

### Total lockdown

**What it is:** the phone becomes a streaming device, not a phone. Best for a spare phone handed to a young child for shows in the car, on a plane, or at bedtime.

**Requirements**
- Device Owner setup: a computer with ADB, and a few minutes with every account signed out. No factory reset needed on most phones; you sign back in afterwards. See [Setup](#setup).
- Wi-Fi, since that is the only connection the streaming apps will have.
- Pull the SIM.

**Limitations**
- SIM blocking needs Android 15+. On older phones, calls and texts are still blocked with a SIM inserted, but mobile data would work, so pull the SIM.
- Emergency calls always work. No app can block them.
- Between sessions the child can open other installed apps and most of Settings. Uninstall what you do not want reachable.
- A forced reboot (holding the power button) ends a session. The restrictions survive it; the pinned session does not.

### Light

**What it is:** the phone stays a working phone, with screen-time sessions on top. Best for an older child who needs to reach family, on a phone you still want protected from being wiped.

**Requirements**
- The same Device Owner setup as Total lockdown. Light is a setting, not a lighter install.
- The SIM stays in.

**Limitations**
- Calls, texts, and mobile data all work outside a session. With **KidLock is the home screen** on, allow the phone and messaging apps too, because only allowed apps open.
- Airplane mode is up to the child. You can switch it on, but they can switch it off; Android has no way to lock it on (see [Why not airplane mode?](#why-not-airplane-mode)).
- Emergency calls, other apps between sessions, and forced reboots behave the same as in Total lockdown.

### Lighter than Light: no KidLock at all

**What it is:** Android's built-in **App pinning** (Settings > Security > App pinning). It keeps the child in one app until it is unpinned.

**Requirements:** none. No computer, no reset, about a minute to turn on.

**Limitations**
- The child sees a "pin this app?" prompt each time.
- Unpinning uses the phone's own lock screen PIN, not a separate parent PIN.
- Nothing else is restricted: no call or text blocking, and no protection against a factory reset.

This is the right choice if all you want is "stay in this one app for a while."

### Fine-tuning

- **USB debugging:** **Block developer options** in Parent settings is on by default in both modes. Turn it off to install updates, and back on afterwards: while it is off, anyone with a computer and a USB cable can end a session without the PIN.
- **Outside installs:** **Block apps and downloaded files from installing other apps** in Parent settings is on by default in both modes. The Play Store still works, and so can another app store that the device's maker built in with its own install rights. Turn it off while you install something else yourself, and back on afterwards.
- **ADB control:** off by default. When on, a computer connected over ADB can change the allowed apps and these settings without the parent screen (see [ADB control](#adb-control)), and USB debugging stays allowed whatever **Block developer options** says. Use it on a device you also use for testing, or one you manage from a computer.
- **Fewer protections:** the anti-tamper set lives in `BASE_RESTRICTIONS` in `KidLockApp.kt`. Removing entries is possible, but without the factory reset block the child can wipe the phone and remove KidLock entirely.

## Why not airplane mode?

Locking airplane mode ON was the original idea. Android cannot do it: the only related Device Owner control, `DISALLOW_AIRPLANE_MODE`, **forces airplane mode off** and keeps it off. We confirmed this on Android 16, where applying it switched the cellular radio back on in the same instant. No public API lets an app turn airplane mode on. Blocking calls, texts, and SIMs reaches the same goal and leaves Wi-Fi alone.

## Build

```bash
./gradlew assembleDebug
```

The APK lands at `app/build/outputs/apk/debug/app-debug.apk`. Android Studio can also open the folder directly.

### Release build

A debug APK is signed with a key that only exists on the computer that built it, so a phone set up from it can only be updated from that same computer. For a phone you will keep updating, install a release build signed with your own key.

1. Create a key once, and keep it (and its password) somewhere safe. Losing it means a phone set up with it can only get a new version after removing Device Owner and uninstalling KidLock.
   ```bash
   keytool -genkeypair -v -keystore kidlock-release.jks -storetype PKCS12 -alias kidlock -keyalg RSA -keysize 4096 -validity 10000
   ```
   Keep the `.jks` file outside the repository. `.gitignore` also excludes `*.jks` as a backstop.
2. Point the build at it, in `local.properties` (not committed) or as environment variables:
   ```properties
   kidlock.keystore=C:/path/to/kidlock-release.jks
   kidlock.keystore.password=your-password
   kidlock.key.alias=kidlock
   ```
   The environment variable names are `KIDLOCK_KEYSTORE`, `KIDLOCK_KEYSTORE_PASSWORD`, and `KIDLOCK_KEY_ALIAS`. Use the same password for the store and the key.
3. Build:
   ```bash
   ./gradlew assembleRelease
   ```
   The signed APK lands at `app/build/outputs/apk/release/app-release.apk`. Without the signing values, Gradle produces `app-release-unsigned.apk`, which Android will not install.

## Setup

### Before you start: sign out, then sign back in

Android only lets an app become Device Owner while **no accounts are signed in** on the phone. That rule applies only at the moment you run the setup command, so this is a temporary sign-out, not a wipe:

1. **Sign out.** Go to Settings > Accounts (sometimes "Passwords & accounts") and remove every account: Google, Samsung, email, and so on. Your apps, photos, and files stay on the phone.
2. **Delete any extra users.** If the phone has a second user or a guest profile, remove it under Settings > System > Users. Only the main user can remain.
3. **Run the setup below.**
4. **Sign back in.** Add your accounts again under Settings > Accounts, or sign in inside the streaming apps. KidLock does not block this.

**When you do need a factory reset:** only if an account refuses to be removed. Some carrier or manufacturer accounts are locked in. On those phones, factory reset, skip every sign-in screen during setup, run the steps below, then sign in. A freshly reset spare phone is also the easiest start if you have one, but it is not required.

### Steps

1. Enable Developer options and USB debugging on the phone, then install the APK (the release build if you plan to install updates later, see [Release build](#release-build)):
   ```bash
   adb install app/build/outputs/apk/release/app-release.apk
   ```
2. Make KidLock the Device Owner:
   ```bash
   adb shell dpm set-device-owner com.quasslabs.kidlock/.AdminReceiver
   ```
3. Connect the phone to your Wi-Fi.
4. Open KidLock, pick a mode, tick the allowed apps (the search box filters the list), set a PIN, and tap **Apply**. With **Block developer options** on (the default), ADB disconnects the moment you tap Apply. That is intended: it stops anyone from reconfiguring the phone over USB.
5. For Total lockdown, pull the SIM card.
6. Hand it over.

To install an update later:

1. Enter **Parent settings**, turn off **Block developer options**, and tap **Apply**.
2. Re-enable USB debugging and connect the phone.
3. Build the new version with the same release key as the installed one, and install it over the top:
   ```bash
   ./gradlew assembleRelease
   adb install -r app/build/outputs/apk/release/app-release.apk
   ```
4. Turn **Block developer options** back on and tap **Apply**.

Android only accepts an update signed with the same key as the installed build. A phone set up from a debug APK can only be updated by a debug build from the same computer; to move it to the release key, remove Device Owner, uninstall, and set it up again from the release APK.

### ADB control

ADB control lets a computer manage KidLock over USB or wireless debugging: install apps with `adb install`, then allow them, without opening Parent settings on the device. It is a per-device setting, and parents can change it at any time.

- **Set it per device at setup.** Before the first PIN is set, the adb shell can run any command below. To keep ADB control on for this device, run `set-adb-control on` before you tap **Apply** for the first time.
- **Parents change it later** with the **Allow a computer to manage KidLock over ADB** switch in Parent settings.
- **While it is on,** USB debugging is never blocked, so ADB stays connected after **Apply**.
- **While it is off and a PIN is set,** every command is refused. Turning it off from the computer is allowed, and takes effect straight away.
- **Only processes running as the adb shell (or root) can use it.** Ordinary apps on the device are refused even when it is on. Apps such as Shizuku or LADB, which run commands through wireless debugging, count as the adb shell; installing one needs Parent settings or the Play Store.
- **Commands can run while Parent settings is open.** Apply keeps them: it only overwrites the switches and app ticks the parent changed on that screen.

Commands (each one is applied immediately):

```bash
KL="adb shell content call --uri content://com.quasslabs.kidlock.adb"
$KL --method status
$KL --method allow --arg com.example.app      # the app must be installed and have a home-screen icon
$KL --method disallow --arg com.example.app
$KL --method set-adb-control --arg on         # or off
$KL --method set-block-debugging --arg off    # or on; not enforced while ADB control is on
$KL --method set-paused --arg on              # or off; see Pause below
$KL --method remote-status                    # see Recovery from a computer
```

The reply is a `Bundle[{result=...}]` line. A refused call shows a `SecurityException`.

**The trade-off:** while ADB control is on, USB debugging is never blocked. Anyone with a computer and a USB cable who can get past the "Allow USB debugging?" prompt on the device can change the allowed apps, end a session, and run any other adb command. The PIN still guards the screens on the device itself.

### Pause

**Pause KidLock** in Parent settings turns KidLock off without removing it, for example to test other apps on the device. While it is paused, every restriction is lifted, a running session ends, KidLock stops being the home screen, and tapping an app in KidLock opens it without a lock. KidLock stays Device Owner and keeps every setting, so **Resume KidLock** puts everything back as it was. Pausing needs a PIN to be set first.

From a computer with ADB control on, run `set-paused --arg on` or `--arg off`. `status` shows `paused=true` while it is paused.

While KidLock is paused, nothing protects the device: anyone holding it can factory reset it, add users, or change any setting. Resume cannot close apps that were opened while paused, so close them (and clear Recents) before handing the device back. Apply still saves settings while paused; they take effect on Resume.

### Curfew

**Curfew** in Parent settings sets hours when no app opens, with one pair of times for school nights (Sunday to Thursday) and one for weekend nights (Friday and Saturday). It is off by default. Times show as 8:00 PM; a switch changes them to 20:00. Set both times the same to skip curfew on those nights.

- Five minutes before it starts, a short "Bedtime in 5 minutes" message shows over whatever is open.
- When it starts, a bedtime screen covers the device and the app in the current session closes. An app opened outside a session is covered but keeps running, so its sound can carry on. Home, Recents, Back, and turning the screen off do nothing, and it comes back after a reboot. On Android 11 and older, another app's floating window could still show on top of it, so do not allow apps that use them.
- **Parent unlock** on that screen asks for a parent, then offers 15 minutes, 30 minutes, 1 hour, or the rest of the night. The device locks again when the extra time runs out. To take extra time back early, change the curfew hours, or switch curfew off, tap Apply, and switch it on again.
- The device's own screen lock does not get past curfew, so a child who knows that PIN is still locked out (unless [the device's own unlock](#the-devices-own-unlock) is allowed to stand in for the KidLock PIN).
- Curfew works offline. It uses the device's clock, which KidLock stops anyone from changing in Settings. A battery that drains completely can reset the clock on some devices, so check the time after that.
- There is no dialer on the bedtime screen. On a device that needs to make emergency calls, set a screen lock and turn on **Ask for the screen lock during a session**, so Android's own lock screen, with its emergency button, is one press of the power button away.
- Closing an app loses whatever it had not saved. KidLock moves it to the background two seconds before closing it, which is when most games save.
- Nothing is enforced while KidLock is paused, and that includes curfew.

### Unlock log

Curfew keeps a log of every parent unlock, every extra time given, and every wrong KidLock PIN during curfew hours, including hours a parent has already opened with extra time. Each entry has the time, what was opened, and how. See it under **Unlock log** in Parent settings.

- **Photos** are off by default. With the switch on, KidLock takes one front camera photo with each unlock and wrong PIN. The bedtime screen says so, and Android 12 and later show a camera dot. During extra time there is no such notice. If a photo could not be taken, the entry says "Photo not taken".
- **Entries are kept for at least 90 days.** They are removed after another week of the device being on, so setting the clock ahead does not erase them. An entry made while the clock was wrong, such as after a flat battery, is kept.
- **If storage is full,** the unlock still works but may not be logged.
- **KidLock has no button to delete entries**, and Android is built not to let anyone clear the data of a Device Owner app. Removing Device Owner and uninstalling KidLock, or a factory reset, does erase the log.
- **Everything stays on the device.** KidLock still has no network code, so it cannot send an alert.
- Pausing KidLock stops the log along with everything else, and changes made from a computer over ADB are not logged.

### Face check

KidLock can recognize a parent by itself, so nobody has to type a PIN in front of a child. Under **Parent unlock** in Parent settings, tap **Add a face**, enter a name, pick **Parent**, and look at the camera for a few seconds. Add as many parents as you like. From then on, Parent unlock, Hold for Done, and Parent settings open the camera. The parent looks at the tablet, turns their head to the side the arrow shows, and looks back. A voice says which side, beeps ask for the turn, and a ding confirms it. **Use PIN** is always there as well.

- **A refused try does not close the window.** KidLock says what went wrong and offers **Try again** and **Use PIN**. The window closes by itself after a minute.
- **Kids can be saved too,** as **Kid**. Their faces never unlock anything. Saving them helps KidLock refuse a child who looks like a parent, so do it if any of them does.
- **The side is random,** each turn has four seconds, and a wrong turn, a second face, or a pause ends the check. Tilting or rotating a flat photo does not count as a turn, and neither does flicking from a front photo to a side photo: the head has to be seen moving.
- **One turn is enough for a parent.** Each refused try adds one, up to three, until someone unlocks.
- **A face opens Parent settings, but not every change in them.** Changing faces or the PIN, pausing, removing Device Owner, changing curfew times, and switching off curfew, the home screen, the debugging block or the install block still take the PIN. So does turning on ADB control or the device's own unlock.
- **Refused tries lock the face check** like wrong PINs do, and stopping a check after showing a face counts as one: after 5, for 30 seconds, doubling up to an hour. The PIN still works. During curfew hours, refused tries go into the [unlock log](#unlock-log).
- **It is not a bank vault.** An ordinary camera sees no depth. A video of a parent turning to the right side has an even chance on the first try after each unlock, and less on the tries after that. Someone quick with several such videos, several photos of a parent from different angles, a photo curled into a tube, a mask, or an identical twin may get through. Do not let a child film you unlocking. It also needs some light.
- **Faces stay on the device,** as lists of numbers rather than photos, in the app's private storage. **Remove a face** deletes them. KidLock has no network code, so they cannot be sent anywhere.

The faces are compared on the device by two models that ship inside the app (see [Third-party parts](#third-party-parts)), which make KidLock much bigger than it was.

### The device's own unlock

The device's own face or fingerprint unlock can stand in for the PIN as well. KidLock's [face check](#face-check) is the better choice where it works, and is used first when a parent's face is saved. With **The device's own unlock works instead of the KidLock PIN** on, Parent unlock, Hold for Done, and Parent settings accept a face or fingerprint saved on the device, with **Use PIN** as the fallback. It needs a screen lock and Android 9 or later, and is off by default.

- On devices that share the check with apps, KidLock asks for the face or fingerprint directly.
- Many tablets keep face unlock to the lock screen. On those, KidLock asks the parent to press the power button twice and open the lock screen, within a minute, and takes that as the answer. The screen lock PIN counts too. KidLock then asks "Approve?" for ten seconds. Tap **No** if a child handed you the device and you did not mean to give parent access.

Android only tells KidLock that the unlock worked, never who did it. So before turning it on:

- Enroll only the parents, in the device's own Settings. How many faces it can hold depends on the device; many hold one.
- Do not use Android's Extend Unlock (Smart Lock), which keeps the device open in trusted places or while it is carried.
- Keep the device's screen lock PIN from the children. Anyone who knows it can enroll their own face, and with this switch on it can stand in for the KidLock PIN.

Face unlock that relies on an ordinary camera can also be fooled by a photo or a close relative, and a sleeping parent's face or finger may work too.

**Ask for the screen lock during a session** (Android 9 or later) makes the child bring the device to a parent every time the screen has been off. Without it, Android skips the screen lock while an app is pinned. Turning on the device's own unlock above includes it.

## Wireless updates (optional)

KidLock has no network code, so a separate small app, **KidLock Updates** (the `updater` folder), looks for new versions. It reads a list from a computer in your home, downloads what is newer, and hands it to KidLock. It asks Android for a check every hour on Wi-Fi, but Android may wait many hours on a device that is lying unused. KidLock installs it without anyone tapping Install, which only a Device Owner may do.

- **It waits until the screen is off,** because an update closes the app. **Update now** in the app does not wait. KidLock itself is never updated during a session, because that would end the session.
- **It only updates KidLock, KidLock Updates and Spellwright,** and only when they are already installed. The file must have a higher version than the installed app, and Android refuses another signing key. An update that fails is tried again a day later.
- **Only an app signed with KidLock's own key can hand over updates.** If you build KidLock yourself, sign both apps with the same key.
- **The server is any computer that serves files.** Plain http is accepted only for addresses inside the home. Prepare the folder with `tools/publish_updates.py`.

Install KidLock first, then KidLock Updates. Then set the address from a computer. It cannot be changed on the device, so a child cannot point it somewhere else:

```
adb shell content call --uri content://com.quasslabs.kidlock.updates.setup --method set-server --arg http://192.168.1.10:8080/tablets/
```

## Recovery from a computer (optional)

For the day somebody forgets a PIN, or changes one without telling you. A computer you choose can then replace the KidLock PIN, turn debugging back on, and, where Android allows it, remove or replace the device's own screen lock. It is off until that computer sets it up over ADB.

- **Keys.** The computer keeps a private key. The device only gets the public half, and carries out nothing that is not signed with the private one. Each request is for one device, runs once, and runs out (after an hour unless you say otherwise). A new PIN is encrypted for that device.
- **Answers.** The device signs what it did, so nobody else on the network can claim that a request was carried out or refused.
- **The way there.** While its screen is on, the device asks a server on your home network for a request every 20 seconds, through the [KidLock Updates](#wireless-updates-optional) app. The server only passes text on and does not have to be trusted. Away from home, nothing happens.
- **After a restart** the screen lock can be changed before anyone has unlocked the device, if it joins Wi-Fi by then. The other requests wait until its screen has been unlocked once.

**The device's own screen lock needs the right setup order.** Android lets a Device Owner replace a forgotten screen lock only if the device had a Device Owner before its first setup was finished. On a device that was already in use when KidLock became Device Owner with the command under [Setup](#setup), Android has removed that ability for good, and only a factory reset brings it back. `remote-status` tells which one you have: `ready`, `waiting for one normal unlock`, or `not possible on this device until a factory reset`. Where it is not possible, you can still do without a separate screen lock: turn on **KidLock is the home screen** and remove the device's own PIN. KidLock's PIN is then the only one, and that one can be replaced.

To set it up, with ADB control on and both apps installed:

```bash
pip install cryptography
python tools/remote.py new-key                       # keep this in a password manager
export KIDLOCK_REMOTE_KEY="$(<command of your password manager that prints that key>)"    # keeps it out of the shell history
python tools/remote.py public-key
adb shell "content call --uri content://com.quasslabs.kidlock.adb --method remote-setup --arg '<server address> <public key>'"
```

The reply has the name of the device and its two keys. To send something, make a request and put it on the server:

```bash
python tools/remote.py request debugging --device <device>
python tools/remote.py request set-kidlock-pin --device <device> --device-key <key>    # type the PIN, then Enter
```

The server answers `GET <server address>/<device>` with that line, or with nothing when there is no request. It also gets a `POST` at the same address with the answer. `python tools/remote.py answer --answer-key <answer_key>` checks that one and shows what it says, such as `{"id": 1800000000000, "result": "done: KidLock has the new PIN"}`. To take a request back, send a `cancel` request in its place: older ones are worthless once the device has seen it. Plain `http` works only for addresses on the home network.

**The trade-off:** whoever has the private key and can reach that server gets into the device. Parent settings shows when recovery is on, and **Turn off recovery** there, which takes the KidLock PIN, ends it.

## KidLock Parent (optional)

**KidLock Parent** (the `parent` folder) is a separate app for the parent's own phone. It shows the children's computers and the lamps in the home: the curfew, whether a computer is on, who is using it, and buttons for extra time, lock, sign out and shut down. KidLock itself stays free of network code, and this app does not control KidLock on a child's device.

It needs a small server in your home that answers the requests below. That server is not part of this repository. You sign in once with a PIN, and the server gives the phone its own key. Plain http is accepted only for addresses inside the home, so anyone on the same Wi-Fi who can record its traffic could copy that key. The phone stays signed in, so keep a screen lock on it.

| Request, below `<address>/api/parent` | Body | Answer |
|---|---|---|
| `POST /login` | `{"pin": "..."}` | `{"token": "..."}`, or 403 with `{"wait": <seconds>}` |
| `POST /logout` | `{}` | `{}` |
| `GET` (the address itself) | | the status |
| `POST /act` | `{"pc": "...", "action": "..."}` | the status |
| `POST /lamp` | `{"lamp": "...", "on": true}` | the status, or 502 when the lamps do not answer |

All but `/login` need the header `Authorization: Bearer <token>`, and answer 401 when the key is not valid. The actions are `add30`, `add60`, `tonight` (no curfew tonight), `normal`, `pause`, `lock`, `signout` and `shutdown`. The status is:

```json
{"boys": [{"pc": "id", "name": "Name", "line": "Allowed. Locks at 8:00 PM.", "link": "On, signed in.", "adult": false, "job": ""}],
 "lamps": [{"id": "dad", "name": "Dad light", "on": true, "reachable": true, "note": ""}]}
```

`lamps` is `null` when they do not answer. Build it with `./gradlew :parent:assembleRelease`, using the same signing values as KidLock. To have the address filled in, set `kidlock.parent.server` in `local.properties` or `KIDLOCK_PARENT_SERVER` in the environment.

## Daily use

- Open KidLock: it shows the allowed apps as an icon grid, with a search box to find one quickly.
- Tapping one starts a locked session. Home, Recents, and the power menu are disabled; the child stays in that app.
- Backing out of the app lands on the KidLock lock screen, with a big, colorful **Back to app** and a small **Hold for Done**.
- **Hold for Done** needs a 3-second press, then the PIN (or a parent's face or fingerprint), then ends the session. A quick tap does nothing.
- **Kid level** (Parent settings, separate from Total/Light): **Little kid** stays in one app per session. **Big kid** gets a **Switch app** button on the session screen; holding it for 1 second opens a grid of the allowed apps. **Free** opens that grid with a plain tap. The phone stays locked to the allowed apps at every level, and only Hold for Done plus the PIN ends a session.
- **Power button:** turning the screen off and back on during a session also brings up **Back to app** and **Hold for Done**. Use it when an app (many games) ignores Back. A Parent settings switch turns this off.
- **Parent settings** on the main screen also asks for the PIN.
- **KidLock as the home screen** (Parent settings switch): Home always returns to "Pick an app", and that screen is locked like a session: no taskbar, Recents, or notification shade, and only the allowed apps open. If the device has a screen lock, it is asked for each time the screen has been off, in sessions too.
- **Open an app** in Parent settings opens any app, such as the Play Store or Settings, without a lock, so a parent can install things without turning the home screen off. Home brings the phone back to KidLock and closes that app to the child again.
- After 5 wrong PINs, entry locks for 30 seconds, doubling with each further miss up to an hour.

## How it works

| Piece | What it does |
|---|---|
| `AdminReceiver` | The `DeviceAdminReceiver` that becomes Device Owner. No logic. |
| `KidLockApp.kt` | Application class plus the `KidLock` helper: the list of installed apps, the two restriction sets, and salted SHA-256 PIN storage with lockout in SharedPreferences. |
| `MainActivity` | Shows the ADB command if not Device Owner, otherwise the kid launcher or the PIN-gated parent settings. |
| `LockActivity` | Root of every locked session. Declared `lockTaskMode="if_whitelisted"` and `singleInstance`, so it enters lock task mode on launch, then starts the chosen app on top of itself. |
| `Curfew.kt`, `Bedtime.kt` | The curfew: hours and extra time as plain, unit-tested math, and the alarm that switches the device in and out of it. |
| `BedtimeActivity` | The bedtime screen. A locked task of its own; while curfew is on, KidLock is the only app in the lock task allowlist. |
| `ParentUnlock.kt` | Asks for a parent: the face check, else the device's own unlock, else the PIN. |
| `FaceMatch.kt` | The rules of the face check, as plain, unit-tested code: who counts as a parent, and the look, turn, look steps. |
| `FaceEngine.kt`, `FaceCamera.kt`, `FaceDialog.kt`, `OvalPicture.kt` | The face models, the camera, and the window that shows them. |
| `BootReceiver` | Re-applies the saved policy and the curfew after a reboot, an update, or a clock change. |

Policy calls:

- App allowlist: `setLockTaskPackages(admin, selected apps + KidLock itself)`
- No power menu, Home, or Recents in a session: `setLockTaskFeatures(admin, LOCK_TASK_FEATURE_NONE)` (or `LOCK_TASK_FEATURE_KEYGUARD` when the screen lock is asked for during a session), called after `setLockTaskPackages` because on Android 14+ that call resets the features
- Both modes: `DISALLOW_FACTORY_RESET`, `DISALLOW_SAFE_BOOT`, `DISALLOW_ADD_USER`, `DISALLOW_CONFIG_DATE_TIME` (the PIN lockout relies on the clock)
- Total lockdown adds: `DISALLOW_OUTGOING_CALLS`, `DISALLOW_SMS`, `DISALLOW_CONFIG_MOBILE_NETWORKS`, and `DISALLOW_SIM_GLOBALLY` on Android 15+
- On by default, switchable: `DISALLOW_DEBUGGING_FEATURES`, `DISALLOW_INSTALL_UNKNOWN_SOURCES`

## Limitations worth knowing

- **Emergency calls always work** where the device offers a way to dial; the bedtime screen does not (see [Curfew](#curfew)). Android lets them through without a SIM and regardless of any restriction. No app can change that, and KidLock does not try.
- **Outside a session, and without the home screen switch, the phone is a normal phone, minus the restrictions above.** Lock task only applies while an app is pinned. Between sessions the child can open other installed apps and most of Settings, including Wi-Fi. Uninstall or disable apps you do not want reachable.
- **Without the home screen switch, Recents still works between sessions.** Android only turns it off while the device is locked. After Done, the apps used in the session (and anything opened earlier) stay in Recents, and opening one from there starts it without a lock.
- **A forced reboot ends the session.** Holding the power button long enough still restarts most phones, and the phone comes back up outside lock task. The restrictions survive the reboot; the pinned session does not.
- **Recovery mode.** `DISALLOW_FACTORY_RESET` blocks the reset in Settings. A reset from the recovery menu cannot be blocked by any app; it also removes KidLock along with everything else.
- **No floating overlay.** The Done button lives on the KidLock lock screen behind the pinned app, reached with Back or the power button, instead of floating over it. A floating button would need the "Display over other apps" permission plus a foreground service, which Device Owner cannot grant automatically.
- **The power-button return needs KidLock running.** Android only delivers the screen-on signal to an app whose process is alive. If the phone runs very low on memory during a session and closes KidLock in the background, turning the screen off and on goes straight back to the app until the next session; Back still reaches the session screen in apps that honor it.
- **Hold buttons are touch only.** Hold for Done and the Big kid Switch app button need a press held on the screen. Screen readers such as TalkBack cannot activate them.
- **Curfew after a reboot starts once the device is unlocked.** If the device has a screen lock, KidLock cannot run until someone opens it. The bedtime screen appears once Android tells KidLock that startup is finished, which took under five seconds on an emulator and can take longer on a slow tablet. Turn on **KidLock is the home screen** to close that gap: the device then opens on the bedtime screen instead of a normal launcher.
- **Google Play and exact alarms.** Curfew uses `USE_EXACT_ALARM`, which Google Play only accepts from alarm and calendar apps. That does not matter when you install KidLock yourself.
- **Choose allowed apps carefully.** Any app with a home-screen icon can be allowed. Skip Play Store, Chrome, and Settings: from inside them a child can open almost anything else, and the session would no longer mean much.

## Removing Device Owner

A Device Owner app cannot be uninstalled until it gives up Device Owner.

1. Open KidLock, enter **Parent settings**, tap **Remove Device Owner**. This clears every restriction and the lock task allowlist, then calls `clearDeviceOwnerApp`.
2. Uninstall normally, or with:
   ```bash
   adb uninstall com.quasslabs.kidlock
   ```

`adb shell dpm remove-active-admin com.quasslabs.kidlock/.AdminReceiver` also exists, but on most builds it refuses to remove a Device Owner unless the APK was installed as test-only. Use the in-app button.

If you lose the PIN: factory reset the phone from recovery mode.

## Third-party parts

- [OpenCV](https://opencv.org) 4.10, Apache License 2.0
- [SFace](https://github.com/opencv/opencv_zoo/tree/main/models/face_recognition_sface) face recognition model, Apache License 2.0
- [YuNet](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet) face detection model, MIT License, Copyright (c) 2020 Shiqi Yu

The build downloads the two models from OpenCV's GitHub the first time and checks their SHA-256 sums. The app itself downloads nothing.

## License

MIT. See [LICENSE](LICENSE).
