package com.quasslabs.kidlock.parent

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/** The sign-in, then one screen with each child's computer and the lamps. It follows the server while it is open. */
class ParentActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("house", Context.MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    private val network = Executors.newSingleThreadExecutor() // one request at a time, so answers arrive in order
    private val look = Runnable { refresh() }
    private val open = mutableSetOf<String>() // computers with "More" open
    private var shown: House? = null
    private var shownAt = ""
    private var drawn: Any? = null
    private var busy = false // a tap is on its way
    private var doubt: String? = null // the last tap was not confirmed, and the house has not been seen since
    private var visible = false
    private lateinit var message: TextView
    private lateinit var content: LinearLayout

    private val textColor by lazy {
        obtainStyledAttributes(intArrayOf(android.R.attr.textColorPrimary)).run { getColor(0, Color.GRAY).also { recycle() } }
    }
    private val address get() = prefs.getString("address", null)
    private val token get() = prefs.getString("token", null)
    private val ready get() = !busy && doubt == null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        content = column()
        message = text("", 16f).apply {
            visibility = View.GONE
            setTypeface(typeface, Typeface.BOLD)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            defaultFocusHighlightEnabled = false // it would grey the whole screen
            addView(column().apply {
                setPadding(dp(16), dp(12), dp(16), dp(24))
                addView(message)
                addView(content)
            })
        })
        if (token == null) showSignIn()
    }

    override fun onResume() {
        super.onResume()
        visible = true
        if (token == null) return
        if (shown != null) say("Checking... What you see is from $shownAt.")
        refresh()
    }

    override fun onPause() {
        visible = false
        main.removeCallbacks(look)
        super.onPause()
    }

    override fun onDestroy() {
        network.shutdown()
        super.onDestroy()
    }

    // ---- the server

    private fun refresh() {
        main.removeCallbacks(look)
        if (!busy) ask { it.look() }
    }

    /**
     * Something the parent tapped. The buttons stay off until the server answers. When it does not, they stay off
     * until the house has been seen again, so that nobody adds time twice because the first answer got lost.
     */
    private fun change(request: (HouseServer) -> House) {
        if (!ready || token == null) return
        busy = true
        say("Sending...")
        render()
        ask(request)
    }

    private fun ask(request: (HouseServer) -> House) {
        val key = token ?: return
        val server = HouseServer(address ?: return, key)
        val tapped = busy
        network.execute {
            val answer = runCatching { request(server) }
            main.post { if (!isDestroyed && token == key) arrived(answer, tapped) }
        }
    }

    private fun arrived(answer: Result<House>, tapped: Boolean) {
        if (busy && !tapped) return // from before the tap, whose own answer comes next
        busy = false
        var next = EVERY_MS
        when (val error = answer.exceptionOrNull()) {
            null -> {
                say(doubt?.let { "$it The status below is up to date. Check it before you try again." }.orEmpty())
                if (doubt != null) next = READ_THIS_MS
                if (visible) doubt = null // otherwise nobody has read it yet; the next look tells it again
                shown = answer.getOrThrow()
                shownAt = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
            }
            is SignInNeeded -> {
                prefs.edit().remove("token").apply()
                showSignIn()
                return say(error.message.orEmpty())
            }
            is IOException -> if (tapped) {
                doubt = "Not confirmed: ${plain(error)}."
                say("$doubt Checking...")
                next = 0
            } else {
                say(listOfNotNull(doubt, "Can't reach the house: ${plain(error)}. Are you on the home Wi-Fi?",
                    if (shown != null) "What you see is from $shownAt." else null).joinToString("\n"))
            }
            else -> throw error
        }
        render()
        main.removeCallbacks(look)
        if (visible) main.postDelayed(look, next)
    }

    private fun plain(error: IOException) = (error as? HouseProblem)?.message ?: "no answer"

    // ---- the sign-in

    private fun showSignIn() {
        main.removeCallbacks(look)
        busy = false
        doubt = null
        shown = null
        drawn = null
        say("")
        content.removeAllViews()
        val server = EditText(this).apply {
            hint = "House server address"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(address ?: BuildConfig.HOUSE_SERVER)
        }
        val pin = EditText(this).apply {
            hint = "Curfew PIN"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        val enter = button("Sign in") {}
        enter.setOnClickListener { signIn(server.text.toString(), pin.text.toString(), enter) }
        pin.setOnEditorActionListener { _, _, _ -> enter.isEnabled && enter.performClick() }
        content.addView(text("This phone stays signed in, so keep a screen lock on it.", 16f))
        content.addView(server)
        content.addView(pin)
        content.addView(enter)
        (if (server.text.isEmpty()) server else pin).requestFocus()
    }

    private fun signIn(typed: String, pin: String, button: Button) {
        val clean = HouseAddress.clean(typed)
            ?: return say("That address is not accepted. Use an address in your home, or one that starts with https.")
        if (pin.isEmpty()) return say("Type the PIN.")
        button.isEnabled = false
        say("Signing in...")
        network.execute {
            val answer = runCatching { HouseServer(clean, null).signIn(pin) }
            main.post {
                if (isDestroyed) return@post
                button.isEnabled = true
                when (val error = answer.exceptionOrNull()) {
                    null -> {
                        prefs.edit().putString("address", clean).putString("token", answer.getOrThrow()).apply()
                        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(content.windowToken, 0)
                        content.removeAllViews()
                        say("Loading...")
                        refresh()
                    }
                    is SignInNeeded -> say(error.message.orEmpty())
                    is IOException -> say("Can't reach the house: ${plain(error)}. Are you on the home Wi-Fi?")
                    else -> throw error
                }
            }
        }
    }

    private fun signOut() {
        val server = HouseServer(address ?: return, token)
        prefs.edit().remove("token").apply()
        network.execute { runCatching { server.signOut() } } // away from home, the key is still gone from this phone
        showSignIn()
    }

    // ---- the house

    /** Draws only when something changed, so a refresh never takes a button away from under a finger. */
    private fun render() {
        val house = shown
        val next = Triple(house, ready, open.toSet())
        if (next == drawn) return
        drawn = next
        content.removeAllViews()
        if (house != null) {
            house.computers.forEach { content.addView(card(it)) }
            content.addView(lights(house.lamps))
            content.addView(button("Change the hours") { openPage() })
        }
        // Also there when the house was never reached, because signing in again is how the address is changed.
        content.addView(button("Sign out of this phone") {
            confirm("Sign out of this phone?", "You will need the PIN to come back.") { signOut() }
        }.apply { isEnabled = true }) // never off, or a house that moved could not be found again
    }

    private fun card(computer: Computer) = section(computer.name).apply {
        fun send(action: String) = change { it.act(computer.id, action) }
        addView(text(computer.curfew, 18f))
        addView(text(computer.link, 15f))
        if (computer.adult) addView(text("A parent's account is in use.", 15f))
        if (computer.job.isNotEmpty()) addView(text("Work order: ${computer.job}.", 15f))
        addView(row(button("+30 minutes") { send("add30") }, button("+1 hour") { send("add60") }))
        addView(row(button("No curfew tonight") { send("tonight") }, button("Normal hours") { send("normal") }))
        if (computer.id !in open) {
            addView(button("More") { open += computer.id; render() })
            return@apply
        }
        addView(row(button("Lock now") { send("lock") }, button("Curfew off until I say") { send("pause") }))
        addView(row(
            button("Sign out") { confirm("Sign ${computer.name} out now?", "Unsaved games are lost.") { send("signout") } },
            button("Shut down") { confirm("Shut down ${computer.name}'s computer?", "It turns off in 1 minute.") { send("shutdown") } },
        ))
        addView(button("Less") { open -= computer.id; render() })
    }

    private fun lights(lamps: List<Lamp>?) = section("Lights").apply {
        if (lamps == null) addView(text("The lamps did not answer.", 15f))
        lamps?.forEach { lamp ->
            addView(Switch(context).apply {
                text = lamp.name
                textSize = 18f
                minHeight = dp(48)
                isChecked = lamp.on
                isEnabled = ready
                setOnCheckedChangeListener { _, on -> change { it.lamp(lamp.id, on) } } // a drag is not a click
            })
            if (!lamp.reachable) addView(text("This lamp's plug is not answering. It will follow when it is back.", 15f))
            if (lamp.note.isNotEmpty()) addView(text("${lamp.note}.", 15f))
        }
    }

    /** The hours are changed on the server's own page, which asks for the PIN. */
    private fun openPage() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address ?: return)))
        } catch (e: ActivityNotFoundException) {
            say("There is no browser on this phone.")
        }
    }

    // ---- small pieces

    private fun say(text: String) {
        message.text = text
        message.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun confirm(title: String, detail: String, yes: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(detail)
            .setPositiveButton("Yes") { _, _ -> yes() }.setNegativeButton("No", null).show()
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun section(title: String) = column().apply {
        setPadding(0, dp(12), 0, dp(12))
        addView(text(title, 22f).apply { isAccessibilityHeading = true })
    }

    private fun row(vararg buttons: Button) = LinearLayout(this).apply {
        buttons.forEach { addView(it, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)) }
    }

    private fun button(label: String, tap: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        isEnabled = ready
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        setOnClickListener { tap() }
    }

    private fun text(value: String, size: Float) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(textColor)
        setPadding(0, dp(2), 0, dp(4))
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val EVERY_MS = 5_000L
        const val READ_THIS_MS = 15_000L
    }
}
