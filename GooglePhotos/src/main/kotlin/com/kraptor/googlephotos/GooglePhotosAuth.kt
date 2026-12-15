package com.kraptor.googlephotos

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.api.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * Cookie/session storage and the extension settings UI.
 *
 * GooglePhotosPlugin calls [init] and [showSettings]; GooglePhotos reads
 * [cookie], [accountIndex] and [userAgent].
 */
object GPAuth {
    const val PREFS = "google_photos_settings"
    const val KEY_COOKIE = "cookie"
    const val KEY_ACCOUNT = "account_index"
    const val KEY_EMAIL = "email"
    const val KEY_VALIDATED = "validated"

    private const val TAG = "GooglePhotos"

    /** Account-specific library link used after sign-in (Google Photos `/u/N/albums`). */
    private const val DEFAULT_ALBUMS_URL = "https://photos.google.com/u/5/albums"

    /**
     * Google Photos sign-in entry points, tried in order.
     *
     * Loading the account's albums URL signed out makes Google redirect to the
     * Photos sign-in page itself (`service=lh2`, with a fresh `dsh` session hash),
     * so that link is tried first. The explicit sign-in URLs are fallbacks; the
     * `dsh` hash is per-session and must not be hardcoded.
     */
    private val WEB_LOGIN_URLS = listOf(
        DEFAULT_ALBUMS_URL,
        "https://accounts.google.com/v3/signin/identifier" +
            "?continue=https%3A%2F%2Fphotos.google.com%2Fu%2F5%2Falbums" +
            "&followup=https%3A%2F%2Fphotos.google.com%2Fu%2F5%2Falbums" +
            "&osid=1&passive=1209600&service=lh2" +
            "&flowName=GlifWebSignIn&flowEntry=ServiceLogin",
        "https://accounts.google.com/ServiceLogin?service=lh2&passive=1209600&osid=1" +
            "&continue=https%3A%2F%2Fphotos.google.com%2Fu%2F5%2Falbums" +
            "&followup=https%3A%2F%2Fphotos.google.com%2Fu%2F5%2Falbums",
        "https://photos.google.com/login",
    )

    /** Extracts the `N` from a `https://photos.google.com/u/N/...` URL. */
    private val ACCOUNT_INDEX_REGEX = Regex("/u/([0-9]+)(?:[/?#]|$)")

    private val AUTH_COOKIE_NAMES = setOf(
        "SID", "HSID", "SSID", "APISID", "SAPISID",
        "__Secure-1PSID", "__Secure-3PSID", "__Secure-1PAPISID", "__Secure-3PAPISID",
    )

    private val COLOR_BG = Color.parseColor("#1A1C1E")
    private val COLOR_SURFACE = Color.parseColor("#2A2C2E")
    private val COLOR_ACCENT = Color.parseColor("#4285F4")
    private val COLOR_DANGER_BG = Color.parseColor("#331A1A")
    private val COLOR_DANGER_FG = Color.parseColor("#FF8989")

    private var appContext: Context? = null
    private var activityRef: WeakReference<Activity>? = null
    private var settingsShowing = false
    private var lifecycleHooked = false
    private var lastAutoValidatedCookie: String? = null

    fun init(context: Context) {
        val application = context.applicationContext
        appContext = application
        findActivity(context)?.let { activityRef = WeakReference(it) }
        hookActivityLifecycle(application)
    }

    /**
     * Remembers the foreground Activity without referencing host classes.
     *
     * CloudStream/Kototoro may call `Plugin.load()` before any Activity is resumed
     * (cold start), in which case the Context handed to the plugin is the
     * Application, not an Activity. Those hosts never call `load()` again, so a
     * Context captured once would leave the sign-in dialog without a window to
     * show on. Lifecycle callbacks keep the reference current instead.
     */
    private fun hookActivityLifecycle(context: Context) {
        if (lifecycleHooked) return
        val application = context as? Application ?: return
        runCatching {
            application.registerActivityLifecycleCallbacks(
                object : Application.ActivityLifecycleCallbacks {
                    override fun onActivityResumed(activity: Activity) {
                        activityRef = WeakReference(activity)
                    }

                    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}

                    override fun onActivityStarted(activity: Activity) {}

                    override fun onActivityPaused(activity: Activity) {}

                    override fun onActivityStopped(activity: Activity) {}

                    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

                    override fun onActivityDestroyed(activity: Activity) {
                        if (activityRef?.get() === activity) activityRef = null
                    }
                },
            )
            lifecycleHooked = true
            Log.d(TAG, "activity lifecycle hook installed")
        }.onFailure {
            Log.d(TAG, "activity lifecycle hook unavailable: ${it.message}")
        }
    }

    /** The currently usable Activity, or null when the app has none in the foreground. */
    private fun currentActivity(): Activity? {
        activityRef?.get()?.let { activity ->
            if (!activity.isFinishing && !activity.isDestroyed) return activity
        }
        // Fallback for hosts where the lifecycle hook was installed after the
        // Activity had already resumed: CloudStream keeps it in CommonActivity.
        runCatching {
            val cls = Class.forName("com.lagradost.cloudstream3.CommonActivity")
            val instance = cls.getField("INSTANCE").get(null)
            val candidate = runCatching { cls.getMethod("getActivity").invoke(instance) }.getOrNull()
                ?: runCatching { cls.getField("activity").get(instance) }.getOrNull()
            val activity = candidate as? Activity ?: return@runCatching
            if (activity.isFinishing || activity.isDestroyed) return@runCatching
            activityRef = WeakReference(activity)
            return activity
        }
        // Last resort: the framework's resumed activity record.
        runCatching {
            val threadClass = Class.forName("android.app.ActivityThread")
            val thread = threadClass.getMethod("currentActivityThread").invoke(null)
            val records = threadClass.getDeclaredField("mActivities")
                .apply { isAccessible = true }
                .get(thread) as? Map<*, *> ?: return@runCatching
            for (record in records.values) {
                if (record == null) continue
                val activity = record.javaClass.getDeclaredField("activity")
                    .apply { isAccessible = true }
                    .get(record) as? Activity ?: continue
                if (activity.isFinishing || activity.isDestroyed) continue
                activityRef = WeakReference(activity)
                return activity
            }
        }
        return null
    }

    /**
     * Opens the Google Photos settings/sign-in dialog directly on the UI thread.
     * Used when the user taps the "Sign in to Google Photos" tile, so the Sign in
     * button is one tap away instead of hidden in the extension settings menu.
     */
    fun requestSignInFromUi() {
        try {
            val main = Handler(Looper.getMainLooper())
            var attempts = 0
            fun attempt() {
                if (settingsShowing) return
                val activity = currentActivity()
                if (activity != null) {
                    showSettings(activity) { requestHomeReload() }
                    return
                }
                // An Activity is normally resumed within a frame or two; retry
                // briefly instead of silently doing nothing.
                if (attempts++ < 10) {
                    main.postDelayed({ attempt() }, 500L)
                } else {
                    Log.d(TAG, "requestSignInFromUi: no foreground activity available")
                    appContext?.let {
                        Toast.makeText(
                            it,
                            "Couldn't open the sign-in dialog. Open Kototoro/CloudStream settings → " +
                                "Extensions → Google Photos → gear icon, or pull down on this page to refresh.",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
            main.post { attempt() }
        } catch (e: Exception) {
            Log.d(TAG, "requestSignInFromUi failed: ${e.message}")
        }
    }

    /**
     * Best-effort home refresh after signing in. Reflection keeps the plugin free of
     * host-internal class references (MainActivity/Event), which newer CloudStream
     * builds refuse to load from plugins.
     */
    fun requestHomeReload() {
        try {
            val activityClass = Class.forName("com.lagradost.cloudstream3.MainActivity")
            val companion = activityClass.getField("Companion").get(null)
            val event = companion.javaClass
                .getMethod("getReloadHomeEvent")
                .invoke(companion)
            event?.javaClass
                ?.getMethod("invoke", Any::class.java)
                ?.invoke(event, true)
        } catch (e: Throwable) {
            // Not fatal: the user can pull-to-refresh/reopen home manually.
            Log.d(TAG, "home reload event unavailable: ${e.javaClass.simpleName}")
        }
    }

    private fun requireContext(context: Context? = null): Context =
        context ?: appContext ?: error("GPAuth.init was not called")

    fun prefs(context: Context? = null): SharedPreferences =
        requireContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun cookie(context: Context? = null): String =
        prefs(context).getString(KEY_COOKIE, "")?.trim().orEmpty()

    fun setCookie(cookie: String, context: Context? = null) {
        prefs(context).edit()
            .putString(KEY_COOKIE, cookie.trim())
            .putBoolean(KEY_VALIDATED, false)
            .apply()
    }

    fun hasCookie(context: Context? = null): Boolean = cookie(context).isNotEmpty()

    fun clearCookie(context: Context? = null) {
        prefs(context).edit()
            .remove(KEY_COOKIE)
            .remove(KEY_EMAIL)
            .remove(KEY_VALIDATED)
            .apply()
    }

    fun isValidated(context: Context? = null): Boolean =
        prefs(context).getBoolean(KEY_VALIDATED, false)

    private fun setValidated(value: Boolean, context: Context? = null) {
        prefs(context).edit().putBoolean(KEY_VALIDATED, value).apply()
    }

    fun accountIndex(context: Context? = null): Int =
        prefs(context).getString(KEY_ACCOUNT, "0")?.toIntOrNull()?.coerceAtLeast(0) ?: 0

    fun setAccountIndex(index: Int, context: Context? = null) {
        prefs(context).edit().putString(KEY_ACCOUNT, index.coerceAtLeast(0).toString()).apply()
    }

    fun email(context: Context? = null): String? =
        prefs(context).getString(KEY_EMAIL, null)?.takeIf { it.isNotBlank() }

    fun setEmail(value: String?, context: Context? = null) {
        prefs(context).edit().putString(KEY_EMAIL, value.orEmpty()).apply()
    }

    fun userAgent(): String = GPApi.DEFAULT_UA

    // ------------------------------------------------------------------ cookie input parsing

    private fun cookiePairs(cookie: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        for (part in cookie.split(';')) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            val eq = trimmed.indexOf('=')
            if (eq <= 0) continue
            val name = trimmed.substring(0, eq).trim()
            val value = trimmed.substring(eq + 1).trim()
            if (name.isNotEmpty()) result[name] = value
        }
        return result
    }

    /** True when the string contains enough Google auth cookies to look like a signed-in session. */
    fun looksValidCookie(cookie: String): Boolean {
        val names = cookiePairs(cookie).keys
        return names.count { it in AUTH_COOKIE_NAMES } >= 2
    }

    /** Strict check used by the WebView login flow (needs SID plus a session companion). */
    private fun looksLikeWebLogin(cookie: String): Boolean {
        val names = cookiePairs(cookie).keys
        val hasPrimary = "SID" in names || "__Secure-1PSID" in names || "__Secure-3PSID" in names
        val hasCompanion = "HSID" in names || "SSID" in names || "SAPISID" in names ||
            "__Secure-1PAPISID" in names || "__Secure-3PAPISID" in names
        return hasPrimary && hasCompanion
    }

    /** Accepts a raw Cookie header, a Netscape cookies.txt export, or cookie-editor JSON. */
    fun normalizeCookieInput(raw: String): String {
        val text = raw.trim().removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return ""

        // 1) Cookie-Editor / browser JSON export.
        if (text.startsWith("[") || (text.startsWith("{") && text.contains("\"cookies\""))) {
            return parseJsonCookies(text).orEmpty()
        }

        // 2) Netscape cookies.txt export (tab separated, 7 columns).
        val looksNetscape = text.contains("\t") && text.lineSequence().any { line ->
            !line.trimStart().startsWith("#") && line.split('\t').size >= 7
        }
        if (looksNetscape) {
            return parseNetscapeCookies(text)
        }

        // 3) Raw Cookie header (optionally prefixed with "Cookie:").
        var header = text
        if (header.startsWith("cookie:", ignoreCase = true)) {
            header = header.substring("cookie:".length).trim()
        }
        val normalized = header
            .replace("\r\n", "; ")
            .replace('\n', ';')
            .replace('\r', ';')
        val parts = normalized.split(';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (parts.isNotEmpty()) return parts.joinToString("; ")
        return header.replace(Regex("\\s+"), " ").trim()
    }

    private fun parseJsonCookies(text: String): String? {
        return try {
            val array: JSONArray = if (text.startsWith("[")) {
                JSONArray(text)
            } else {
                JSONObject(text).optJSONArray("cookies") ?: return null
            }
            val pairs = linkedMapOf<String, String>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                val value = obj.optString("value", "")
                if (name.isEmpty()) continue
                val domain = obj.optString("domain", "").lowercase()
                if (domain.isNotEmpty() && !domain.contains("google.com")) continue
                pairs[name] = value
            }
            if (pairs.isEmpty()) null else pairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
        } catch (e: Exception) {
            null
        }
    }

    private fun parseNetscapeCookies(text: String): String {
        val pairs = linkedMapOf<String, String>()
        val nowSeconds = System.currentTimeMillis() / 1000L
        for (rawLine in text.lineSequence()) {
            var line = rawLine.trim()
            if (line.isEmpty()) continue
            // Netscape exports prefix HttpOnly cookies with "#HttpOnly_"; those are
            // exactly the auth cookies (SID/HSID/SAPISID), so they must be kept.
            if (line.startsWith("#HttpOnly_")) {
                line = line.removePrefix("#HttpOnly_")
            } else if (line.startsWith("#")) {
                continue
            }
            val cols = line.split('\t')
            if (cols.size < 7) continue
            val domain = cols[0].trim().lowercase()
            if (!domain.contains("google.com")) continue
            val expires = cols[4].trim().toLongOrNull() ?: 0L
            if (expires > 0L && expires < nowSeconds) continue
            val name = cols[5].trim()
            val value = cols[6].trim()
            if (name.isNotEmpty()) pairs[name] = value
        }
        return pairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    // ------------------------------------------------------------------ settings UI

    private fun dp(activity: Activity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private fun roundedDrawable(activity: Activity, color: Int, radiusDp: Int = 12): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(activity, radiusDp).toFloat()
            setColor(color)
        }

    private fun applyTvFocus(activity: Activity, view: View, drawable: GradientDrawable) {
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        view.setOnFocusChangeListener { v, hasFocus ->
            drawable.setStroke(dp(activity, if (hasFocus) 3 else 0), if (hasFocus) Color.WHITE else Color.TRANSPARENT)
            v.scaleX = if (hasFocus) 1.03f else 1f
            v.scaleY = if (hasFocus) 1.03f else 1f
        }
    }

    private fun makeButton(
        activity: Activity,
        text: String,
        bg: Int,
        fg: Int,
    ): Button {
        val drawable = roundedDrawable(activity, bg, 12)
        return Button(activity).apply {
            this.text = text
            isAllCaps = false
            textSize = 15f
            setTextColor(fg)
            gravity = Gravity.CENTER
            background = drawable
            setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10))
            minimumHeight = dp(activity, 48)
            applyTvFocus(activity, this, drawable)
        }
    }

    private fun makeLabel(activity: Activity, text: String, color: Int = Color.WHITE, size: Float = 14f): TextView =
        TextView(activity).apply {
            this.text = text
            setTextColor(color)
            textSize = size
        }

    private fun statusText(context: Context): String {
        val c = cookie(context)
        if (c.isEmpty()) return "Not signed in — sign in below."
        val mail = email(context)
        val idx = accountIndex(context)
        val validated = isValidated(context)
        return buildString {
            append(
                when {
                    !validated -> "Cookies saved, not validated yet"
                    mail.isNullOrBlank() -> "Signed in (email unknown)"
                    else -> "Signed in as $mail"
                },
            )
            append(" · cookies stored on this device only")
            if (idx > 0) append(" · account index $idx")
        }
    }

    private fun toast(activity: Activity, message: String, long: Boolean = false) {
        try {
            Toast.makeText(activity, message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Log.d(TAG, "toast failed: ${e.message}")
        }
    }

    /** Unwraps a ContextThemeWrapper/ContextWrapper chain to find the hosting Activity. */
    private fun findActivity(context: Context?): Activity? {
        var current = context
        var guard = 0
        while (current != null && guard++ < 10) {
            if (current is Activity) return current
            current = (current as? ContextWrapper)?.baseContext
        }
        return null
    }

    fun showSettings(activityContext: Context, onSaved: () -> Unit) {
        val activity = findActivity(activityContext)
        if (activity == null) {
            Toast.makeText(
                activityContext,
                "Open Google Photos settings from the app to sign in.",
                Toast.LENGTH_LONG,
            ).show()
            Log.d(TAG, "showSettings: context is not an Activity")
            return
        }
        activityRef = WeakReference(activity)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedDrawable(activity, COLOR_BG, 20)
            setPadding(dp(activity, 20), dp(activity, 20), dp(activity, 20), dp(activity, 20))
        }

        root.addView(makeLabel(activity, "Google Photos", Color.WHITE, 20f).apply {
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(0, 0, 0, dp(activity, 8))
        })

        val statusView = makeLabel(activity, statusText(activity), Color.parseColor("#B8BDC4"), 13f).apply {
            setPadding(0, 0, 0, dp(activity, 14))
        }
        root.addView(statusView)

        fun refreshStatus() {
            statusView.text = statusText(activity)
        }

        // Account index field.
        root.addView(makeLabel(activity, "Account index (0 = first Google account)", Color.parseColor("#8A9099"), 11f).apply {
            setPadding(0, 0, 0, dp(activity, 4))
        })
        val indexEdit = EditText(activity).apply {
            setText(accountIndex(activity).toString())
            hint = "0"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            textSize = 14f
            inputType = InputType.TYPE_CLASS_NUMBER
            setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12))
            val drawable = roundedDrawable(activity, COLOR_SURFACE, 8)
            background = drawable
            applyTvFocus(activity, this, drawable)
        }
        root.addView(
            indexEdit,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(activity, 14)
            },
        )

        fun saveAccountIndexFromField() {
            val value = indexEdit.text?.toString()?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            setAccountIndex(value, activity)
        }

        fun addButton(button: Button) {
            root.addView(
                button,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(activity, 10)
                },
            )
        }

        val signInBtn = makeButton(activity, "Sign in to Google Photos", COLOR_ACCENT, Color.WHITE)
        val pasteBtn = makeButton(activity, "Paste cookies", COLOR_SURFACE, Color.WHITE)
        val helpBtn = makeButton(activity, "How to get cookies", COLOR_SURFACE, Color.WHITE)
        val validateBtn = makeButton(activity, "Validate session", COLOR_SURFACE, Color.WHITE)
        val diagnoseBtn = makeButton(activity, "Diagnose session", COLOR_SURFACE, Color.WHITE)
        val logoutBtn = makeButton(activity, "Log out", COLOR_DANGER_BG, COLOR_DANGER_FG)
        val closeBtn = makeButton(activity, "Close", COLOR_SURFACE, Color.WHITE)

        addButton(signInBtn)
        addButton(pasteBtn)
        addButton(helpBtn)
        addButton(validateBtn)
        addButton(diagnoseBtn)
        addButton(logoutBtn)

        root.addView(makeLabel(
            activity,
            "Tip: if Google blocks the embedded sign-in (“browser may not be secure”), " +
                "export cookies from a browser where photos.google.com is signed in and use “Paste cookies”. " +
                "Every Google account slot (/u/0…/u/7) is tried automatically. Cookies stay on this device.",
            Color.parseColor("#8A9099"),
            11f,
        ).apply {
            setPadding(0, dp(activity, 2), 0, dp(activity, 14))
        })

        addButton(closeBtn)

        val scroll = ScrollView(activity).apply {
            addView(root)
            setBackgroundColor(Color.TRANSPARENT)
        }

        val dialog = AlertDialog.Builder(activity)
            .setView(scroll)
            .setCancelable(true)
            .create()

        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        signInBtn.setOnClickListener {
            saveAccountIndexFromField()
            showSignInChooser(activity) {
                refreshStatus()
                onSaved()
            }
        }

        helpBtn.setOnClickListener { showCookieHelp(activity) }

        pasteBtn.setOnClickListener {
            saveAccountIndexFromField()
            showPasteDialog(activity) {
                refreshStatus()
                onSaved()
            }
        }

        validateBtn.setOnClickListener {
            saveAccountIndexFromField()
            if (cookie(activity).isEmpty()) {
                toast(activity, "No cookies saved. Sign in or paste cookies first.", long = true)
                return@setOnClickListener
            }
            toast(activity, "Validating session…")
            validateAndSaveEmail(activity) { ok, mail ->
                if (ok) {
                    toast(activity, if (!mail.isNullOrBlank()) "Session OK: $mail" else "Session OK")
                    refreshStatus()
                    onSaved()
                } else {
                    toast(activity, "Session invalid or expired — tap “Diagnose session” to see what Google returned.", long = true)
                    refreshStatus()
                }
            }
        }

        diagnoseBtn.setOnClickListener {
            saveAccountIndexFromField()
            showDiagnostics(activity)
        }

        logoutBtn.setOnClickListener {
            clearCookie(activity)
            clearWebViewCookies()
            refreshStatus()
            toast(activity, "Logged out")
            onSaved()
        }

        closeBtn.setOnClickListener {
            saveAccountIndexFromField()
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            settingsShowing = false
            saveAccountIndexFromField()
        }

        try {
            dialog.show()
        } catch (e: Exception) {
            Log.d(TAG, "showSettings: dialog.show failed: ${e.message}")
            return
        }
        settingsShowing = true
        val width = (activity.resources.displayMetrics.widthPixels * 0.92f).toInt()
            .coerceAtMost(dp(activity, 560))
        dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.window?.decorView?.requestFocus()
        try {
            signInBtn.requestFocus()
        } catch (e: Exception) {
            Log.d(TAG, "requestFocus failed: ${e.message}")
        }

        // Self-heal: cookies saved earlier (or saved by an older build) get checked
        // quietly, so the status line never claims "Signed in" on an unchecked cookie.
        // Only once per cookie: a failed probe walks every account slot.
        val savedCookie = cookie(activity)
        if (savedCookie.isNotEmpty() && !isValidated(activity) && lastAutoValidatedCookie != savedCookie) {
            lastAutoValidatedCookie = savedCookie
            validateAndSaveEmail(activity) { ok, _ ->
                refreshStatus()
                if (ok) onSaved()
            }
        }
    }

    // ------------------------------------------------------------------ sign-in help

    /** Public library URL for the account currently configured. */
    private fun photosUrl(activity: Activity): String {
        val index = accountIndex(activity)
        return if (index > 0) {
            "https://photos.google.com/u/$index/albums"
        } else {
            "https://photos.google.com/albums"
        }
    }

    private fun openUrl(activity: Activity, url: String, preferredPackage: String? = null) {
        val uri = Uri.parse(url)
        if (preferredPackage != null) {
            val preferred = Intent(Intent.ACTION_VIEW, uri).setPackage(preferredPackage)
            if (runCatching { activity.startActivity(preferred) }.isSuccess) return
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { activity.startActivity(intent) }
            .onFailure { toast(activity, "No browser found to open the link.", long = true) }
    }

    private fun openKiwiInstall(activity: Activity) {
        val market = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("market://details?id=com.kiwibrowser.browser"),
        )
        if (runCatching { activity.startActivity(market) }.isSuccess) return
        openUrl(activity, "https://play.google.com/store/apps/details?id=com.kiwibrowser.browser")
    }

    /**
     * Google refuses OAuth/sign-in inside embedded WebViews ("This browser or app
     * may not be secure") and the block is server-side, so no UA tweak can pass it.
     * The supported workaround is importing cookies exported from a real browser.
     */
    private fun showCookieHelp(activity: Activity) {
        val message = """
            Google blocks Google sign-in inside apps, so the embedded page always ends with “This browser or app may not be secure”. Cookie import is the only working method.

            Best way to export (keeps the session alive longer):
            1. Install Kiwi Browser (it supports desktop Chrome extensions).
            2. Add the “Cookie-Editor” extension from the Chrome Web Store.
            3. Open a new incognito window in Kiwi, sign in to Google, then open photos.google.com and your album list — make sure your albums really load.
            4. In Cookie-Editor tap Export → JSON (export all cookies, HttpOnly included) and copy it.
            5. Close the incognito window, come back here → Sign in → Paste cookies → Save.
            6. If Google ever says the session is expired, repeat from step 3 — sessions are short-lived.

            The export must include SID, HSID, SSID, APISID, SAPISID and the __Secure-*PSID cookies (domain .google.com). Cookie-Editor lists HttpOnly cookies too — do not filter them out.

            Every Google account slot (/u/0 … /u/7) is tried automatically, so the account index never has to be guessed.

            Cookie-Editor: chromewebstore.google.com/detail/cookie-editor/hlkenndednhfkekhgcdicdfddnkalmdm

            On a PC you can do the same with Chrome/Firefox + any cookie-export extension.
        """.trimIndent()

        try {
            AlertDialog.Builder(activity)
                .setTitle("How to get Google cookies")
                .setMessage(message)
                .setPositiveButton("Install Kiwi Browser") { _, _ -> openKiwiInstall(activity) }
                .setNeutralButton("Open Photos") { _, _ ->
                    openUrl(activity, photosUrl(activity), "com.kiwibrowser.browser")
                }
                .setNegativeButton("Close", null)
                .show()
        } catch (e: Exception) {
            Log.d(TAG, "showCookieHelp failed: ${e.message}")
            toast(activity, "Open a browser, sign in to photos.google.com, export cookies, then use Paste cookies.", long = true)
        }
    }

    /**
     * Sign-in entry point. Tries to be honest about Google's embedded-WebView block:
     * cookie import is the first option, the WebView stays available as a fallback.
     */
    private fun showSignInChooser(activity: Activity, onSaved: () -> Unit) {
        val options = arrayOf(
            "Paste cookies (recommended)",
            "How to get cookies",
            "Open photos.google.com in a browser",
            "Try embedded WebView (usually blocked)",
        )
        try {
            AlertDialog.Builder(activity)
                .setTitle("Sign in to Google Photos")
                .setMessage(
                    "Google does not allow Google sign-in inside apps: the embedded page ends with " +
                        "“This browser or app may not be secure”.\n\n" +
                        "Sign in with a browser that can export cookies, then paste them here. " +
                        "On a phone, Kiwi Browser + Cookie-Editor works.",
                )
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> showPasteDialog(activity) { onSaved() }
                        1 -> showCookieHelp(activity)
                        2 -> openUrl(activity, photosUrl(activity), "com.kiwibrowser.browser")
                        3 -> openWebviewLogin(activity) { onSaved() }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        } catch (e: Exception) {
            Log.d(TAG, "showSignInChooser failed: ${e.message}")
            showPasteDialog(activity) { onSaved() }
        }
    }

    // ------------------------------------------------------------------ session diagnostics

    private fun copyToClipboard(activity: Activity, label: String, text: String) {
        try {
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
        } catch (e: Exception) {
            Log.d(TAG, "clipboard failed: ${e.message}")
        }
    }

    private fun readClipboard(activity: Activity): String? = try {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = clipboard?.primaryClip
        if (clip == null || clip.itemCount == 0) null else clip.getItemAt(0).coerceToText(activity)?.toString()
    } catch (e: Exception) {
        Log.d(TAG, "clipboard read failed: ${e.message}")
        null
    }

    /**
     * Shows exactly what Google returns for each `/u/N` slot (no cookie values),
     * so a failed validation can be diagnosed without guessing.
     */
    private fun showDiagnostics(activity: Activity) {
        val cookieValue = cookie(activity)
        if (cookieValue.isEmpty()) {
            toast(activity, "No cookies saved. Sign in or paste cookies first.", long = true)
            return
        }
        toast(activity, "Checking Google session…", long = true)
        val pairs = cookiePairs(cookieValue)
        val names = pairs.keys
        val missing = AUTH_COOKIE_NAMES.filter { it !in names }
        val lengths = AUTH_COOKIE_NAMES.sorted().map { it to (pairs[it]?.length ?: 0) }
        CoroutineScope(Dispatchers.Main).launch {
            val result = withContext(Dispatchers.IO) {
                coroutineScope {
                    val probesAsync = async {
                        try {
                            GPApi.diagnose(cookieValue, GPApi.DEFAULT_UA)
                        } catch (e: Exception) {
                            Log.d(TAG, "diagnose failed: ${e.message}")
                            emptyList()
                        }
                    }
                    val transportAsync = async {
                        try {
                            GPApi.transportProbe(GPApi.DEFAULT_UA)
                        } catch (e: Exception) {
                            Log.d(TAG, "transport probe failed: ${e.message}")
                            null
                        }
                    }
                    val stacksAsync = async {
                        try {
                            GPApi.stackProbes(cookieValue, GPApi.DEFAULT_UA)
                        } catch (e: Exception) {
                            Log.d(TAG, "stack probes failed: ${e.message}")
                            emptyList()
                        }
                    }
                    Triple(probesAsync.await(), transportAsync.await(), stacksAsync.await())
                }
            }
            val probes = result.first
            val transport = result.second
            val stacks = result.third
            val own = stacks.firstOrNull { it.label == "own client" }
            val host = stacks.firstOrNull { it.label == "host app" }
            val alive = try {
                !activity.isFinishing && !activity.isDestroyed
            } catch (e: Exception) {
                true
            }
            if (!alive) return@launch

            val emptyValues = lengths.filter { it.second <= 0 }.map { it.first }
            val verdict = when {
                missing.isNotEmpty() -> "INCOMPLETE — missing cookies: ${missing.joinToString(", ")}"
                emptyValues.isNotEmpty() -> "INCOMPLETE — empty values: ${emptyValues.joinToString(", ")}"
                own != null && own.signedIn -> "VALID — Google served the signed-in album page"
                transport != null && transport.error != null ->
                    "UNKNOWN — network blocked the header check (${transport.error})"
                own != null && !own.signedIn && transport != null && transport.cookieReached ->
                    "EXPIRED — Google treats these cookies as signed out; export a fresh session"
                else -> "UNKNOWN — see probes below"
            }

            val report = buildString {
                appendLine("VERDICT: $verdict")
                appendLine()
                appendLine("Cookie names present: ${names.sorted().joinToString(", ")}")
                if (missing.isNotEmpty()) {
                    appendLine("Missing auth cookies: ${missing.joinToString(", ")}")
                }
                appendLine("Auth value lengths: ${lengths.joinToString(" ") { "${it.first}=${it.second}" }}")
                if (transport != null) {
                    val where = transport.url.substringAfter("//").substringBefore('/')
                    if (transport.cookieReached) {
                        appendLine("Header check: Cookie header reached $where (probe cookie echoed)")
                    } else {
                        appendLine("Header check: Cookie header did NOT reach $where${transport.error?.let { " ($it)" } ?: ""}")
                    }
                }
                for (stack in stacks) {
                    append("${stack.label} /albums: ")
                    if (stack.error != null) {
                        appendLine("error: ${stack.error}")
                        continue
                    }
                    append("HTTP ${stack.code}")
                    if (stack.signedIn) append(" · signed in") else append(" · signed out")
                    if (stack.finalUrl.isNotBlank()) append(" · ${stack.finalUrl}")
                    appendLine()
                }
                if (host != null && own != null && own.signedIn && !host.signedIn) {
                    appendLine("Note: the host app's HTTP client loses the cookie; the plugin now uses its own client for every Google request.")
                }
                appendLine("Account index setting: ${accountIndex(activity)}")
                appendLine()
                if (probes.isEmpty()) {
                    appendLine("No slot probes ran (network error).")
                }
                for (probe in probes) {
                    append("u/${probe.index}: ")
                    if (probe.error != null) {
                        appendLine("error: ${probe.error}")
                        continue
                    }
                    append("HTTP ${probe.httpCode}")
                    if (probe.redirectedToLogin) append(" · redirected to login")
                    append(
                        " · WIZ=${probe.hasWizData} at=${probe.hasAtToken} " +
                            "initData=${probe.hasInitData} rpc=${probe.hasBatchexecute} " +
                            "len=${probe.htmlLength}",
                    )
                    if (probe.finalUrl.isNotBlank()) append(" · ${probe.finalUrl}")
                    appendLine()
                }
            }

            try {
                AlertDialog.Builder(activity)
                    .setTitle("Session diagnostics")
                    .setMessage(report)
                    .setPositiveButton("Copy report") { _, _ ->
                        copyToClipboard(activity, "Google Photos diagnostics", report)
                        toast(activity, "Diagnostics copied")
                    }
                    .setNegativeButton("Close", null)
                    .show()
            } catch (e: Exception) {
                Log.d(TAG, "showDiagnostics dialog failed: ${e.message}")
                copyToClipboard(activity, "Google Photos diagnostics", report)
                toast(activity, "Diagnostics copied to clipboard", long = true)
            }
        }
    }

    // ------------------------------------------------------------------ paste cookies dialog
    private fun showPasteDialog(activity: Activity, onSaved: () -> Unit) {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20), dp(activity, 12), dp(activity, 20), dp(activity, 8))
        }
        container.addView(makeLabel(
            activity,
            "Google blocks sign-in inside apps. Sign in with a real browser where photos.google.com is open, " +
                "export cookies (Kiwi Browser + Cookie-Editor → Export), then paste the JSON or Cookie header here. " +
                "If the export is on your clipboard it is filled in automatically. " +
                "Entries are filtered to google.com automatically.",
            Color.parseColor("#B8BDC4"),
            12f,
        ).apply {
            setPadding(0, 0, 0, dp(activity, 8))
        })

        val clipText = readClipboard(activity)?.trim().orEmpty()
        val prefill = if (clipText.length > 40 && clipText.contains("SID=")) {
            clipText
        } else {
            cookie(activity)
        }
        val edit = EditText(activity).apply {
            setText(prefill)
            hint = "Cookie: SID=…; HSID=…; SSID=…"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            textSize = 13f
            minLines = 6
            maxLines = 12
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12))
            background = roundedDrawable(activity, COLOR_SURFACE, 8)
        }
        val editScroll = ScrollView(activity).apply {
            addView(edit)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(activity, 180),
            )
        }
        container.addView(editScroll)

        val dialog = AlertDialog.Builder(activity)
            .setTitle("Paste Google cookies")
            .setView(container)
            .setPositiveButton("Save", null)
            .setNeutralButton("Help", null)
            .setNegativeButton("Cancel", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                showCookieHelp(activity)
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val raw = edit.text?.toString().orEmpty()
                val normalized = normalizeCookieInput(raw)
                if (normalized.isEmpty()) {
                    toast(activity, "No cookie entered", long = true)
                    return@setOnClickListener
                }
                if (!looksValidCookie(normalized) && !normalized.contains("SID=")) {
                    toast(activity, "That doesn't look like a Google cookie (missing SID). Not saved.", long = true)
                    return@setOnClickListener
                }
                setCookie(normalized, activity)
                setEmail(null, activity)
                toast(activity, "Cookies saved. Validating…")
                dialog.dismiss()
                validateAndSaveEmail(activity) { ok, mail ->
                    if (ok) {
                        toast(activity, if (!mail.isNullOrBlank()) "Session OK: $mail" else "Session OK", long = true)
                    } else {
                        toast(
                            activity,
                            "Cookies saved, but validation failed — tap “Diagnose session” for details.",
                            long = true,
                        )
                    }
                    onSaved()
                }
            }
        }

        try {
            dialog.show()
        } catch (e: Exception) {
            Log.d(TAG, "showPasteDialog: dialog.show failed: ${e.message}")
            return
        }
        val width = (activity.resources.displayMetrics.widthPixels * 0.92f).toInt()
            .coerceAtMost(dp(activity, 560))
        dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    // ------------------------------------------------------------------ session validation

    private fun validateAndSaveEmail(activity: Activity, onResult: (Boolean, String?) -> Unit) {
        val cookieValue = cookie(activity)
        val account = accountIndex(activity)
        if (cookieValue.isEmpty()) {
            onResult(false, null)
            return
        }
        val scope = CoroutineScope(Dispatchers.Main)
        scope.launch {
            val session = withContext(Dispatchers.IO) {
                try {
                    // Cookie exports usually come from the default /u/0 slot; try the
                    // configured index first, then every slot and adopt the working one.
                    GPApi.bootstrapAny(cookieValue, account, GPApi.DEFAULT_UA)
                } catch (e: Exception) {
                    Log.d(TAG, "validate failed: ${e.message}")
                    null
                }
            }
            if (session != null) {
                if (session.accountIndex != account) {
                    setAccountIndex(session.accountIndex, activity)
                    Log.d(TAG, "validate: account index ${account} -> ${session.accountIndex}")
                }
                session.email?.let { setEmail(it, activity) }
                setValidated(true, activity)
            } else {
                setValidated(false, activity)
            }
            val alive = try {
                !activity.isFinishing && !activity.isDestroyed
            } catch (e: Exception) {
                true
            }
            if (alive) {
                if (session != null) onResult(true, session.email) else onResult(false, null)
            } else {
                Log.d(TAG, "validate finished after activity closed: ${if (session != null) "ok" else "failed"}")
            }
        }
    }

    // ------------------------------------------------------------------ WebView login

    private fun clearWebViewCookies() {
        try {
            val cm = CookieManager.getInstance()
            val urls = listOf(
                "https://photos.google.com",
                "https://accounts.google.com",
                "https://www.google.com",
                "https://google.com",
            )
            for (url in urls) {
                val cookies = cm.getCookie(url) ?: continue
                for (pair in cookies.split(';')) {
                    val name = pair.substringBefore('=', "").trim()
                    if (name.isEmpty()) continue
                    try {
                        val secure = if (name.startsWith("__Secure-") || name.startsWith("__Host-")) "; Secure" else ""
                        val expired = "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; path=/$secure"
                        cm.setCookie(url, expired)
                        if (!name.startsWith("__Host-")) {
                            cm.setCookie(url, "$expired; domain=.google.com")
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "clear cookie '$name' failed: ${e.message}")
                    }
                }
            }
            cm.flush()
        } catch (e: Exception) {
            Log.d(TAG, "clearWebViewCookies failed: ${e.message}")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openWebviewLogin(activity: Activity, onDone: () -> Unit) {
        val webView = try {
            // Android's InputMethodManager only routes the soft keyboard to views
            // that report themselves as text editors. A plain WebView says "no"
            // (the old AlertDialog+WebView keyboard bug), so report true here.
            object : WebView(activity) {
                override fun onCheckIsTextEditor(): Boolean = true
            }
        } catch (e: Exception) {
            Log.d(TAG, "WebView unavailable: ${e.message}")
            toast(activity, "WebView is unavailable on this device. Use “Paste cookies” instead.", long = true)
            return
        }
        webView.apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportMultipleWindows(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.setNeedInitialFocus(true)
            settings.userAgentString = GPApi.DEFAULT_UA
            setBackgroundColor(Color.BLACK)
            isFocusable = true
            isFocusableInTouchMode = true
            // Re-focus the WebView on every touch so tapping an already-focused
            // field still asks the IME to open.
            setOnTouchListener { v, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    v.requestFocus()
                }
                false
            }
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        var currentPageUrl = ""
        var detectedAccountIndex: Int? = null
        var loginAttempt = 0
        var flowActive = true
        var blockHandler: (() -> Unit)? = null
        var blockHandled = false

        fun notePageUrl(url: String?) {
            if (url.isNullOrBlank()) return
            currentPageUrl = url
            if (url.startsWith("https://photos.google.com")) {
                ACCOUNT_INDEX_REGEX.find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?.let { detectedAccountIndex = it }
            }
        }

        fun loadLoginPage() {
            if (!flowActive || loginAttempt >= WEB_LOGIN_URLS.size) return
            val url = WEB_LOGIN_URLS[loginAttempt++]
            Log.d(TAG, "sign-in: loading page $loginAttempt/${WEB_LOGIN_URLS.size}")
            runCatching { webView.loadUrl(url) }
                .onFailure {
                    Log.d(TAG, "sign-in: loadUrl failed: ${it.message}")
                    loadLoginPage()
                }
        }

        fun handleLoginHttpFailure(reason: String) {
            if (!flowActive) return
            if (loginAttempt < WEB_LOGIN_URLS.size) {
                toast(activity, "Google sign-in page failed ($reason). Trying another link…", long = true)
                loadLoginPage()
            } else {
                toast(
                    activity,
                    "Couldn't open Google sign-in ($reason). Use “Paste cookies” instead.",
                    long = true,
                )
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                notePageUrl(url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                notePageUrl(url)
                val page = url.orEmpty()
                if (page.contains("/signin/rejected") ||
                    page.contains("/CheckCookie") ||
                    page.contains("disallowed_useragent")
                ) {
                    blockHandler?.invoke()
                    return
                }
                if (page.contains("accounts.google.com")) {
                    // Google renders the block page in-place in some flows; check the text.
                    view?.evaluateJavascript(
                        "(function(){try{var t=(document.body&&document.body.innerText)||'';" +
                            "return t.indexOf('may not be secure')>=0;}catch(e){return false;}})()",
                    ) { result ->
                        if (result == "true") blockHandler?.invoke()
                    }
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val url = request?.url?.toString().orEmpty()
                if (url.startsWith("http://") || url.startsWith("https://")) return false
                // Don't let intent://, market:// etc. break the sign-in WebView.
                Log.d(TAG, "sign-in: blocked non-http link ${url.take(40)}")
                return true
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame != true) return
                val desc = error?.description?.toString().orEmpty()
                Log.d(TAG, "sign-in: page error ${error?.errorCode} $desc")
                handleLoginHttpFailure(desc.ifBlank { "network error" })
            }

            @Suppress("DEPRECATION", "OverridingDeprecatedMember")
            override fun onReceivedError(
                view: WebView?,
                errorCode: Int,
                description: String?,
                failingUrl: String?,
            ) {
                super.onReceivedError(view, errorCode, description, failingUrl)
                // Legacy callback for API < 23 devices.
                Log.d(TAG, "sign-in: page error (legacy) $errorCode ${description.orEmpty()}")
                handleLoginHttpFailure(description?.ifBlank { "network error" } ?: "network error")
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request?.isForMainFrame != true) return
                val code = errorResponse?.statusCode ?: 0
                Log.d(TAG, "sign-in: page http error $code")
                if (code >= 400) handleLoginHttpFailure("HTTP $code")
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                // Keep popup windows (account chooser / consent) inside the same WebView.
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                transport.webView = view
                resultMsg.sendToTarget()
                return true
            }
        }

        // D-pad center/enter triggers a click on the focused DOM element (TV usability).
        webView.setOnKeyListener { v, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
            ) {
                (v as? WebView)?.evaluateJavascript(
                    "(function(){var el=document.activeElement;if(!el)return;" +
                        "var o={bubbles:true,cancelable:true,view:window};" +
                        "el.dispatchEvent(new MouseEvent('mousedown',o));" +
                        "el.dispatchEvent(new MouseEvent('mouseup',o));" +
                        "el.dispatchEvent(new MouseEvent('click',o));})();",
                    null,
                )
                true
            } else {
                false
            }
        }

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        container.addView(
            webView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        val buttonRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#111214"))
            setPadding(dp(activity, 8), dp(activity, 8), dp(activity, 8), dp(activity, 8))
        }

        val doneBtn = makeButton(activity, "I'm done — use current cookies", COLOR_ACCENT, Color.WHITE)
        val cancelBtn = makeButton(activity, "Cancel", COLOR_SURFACE, Color.WHITE)
        buttonRow.addView(
            doneBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(activity, 8)
            },
        )
        buttonRow.addView(
            cancelBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        container.addView(
            buttonRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        // A plain Dialog (not AlertDialog) is used on purpose: AlertDialog installs
        // window flags that stop the soft keyboard from opening over a WebView.
        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(container)
            setCancelable(false)
        }

        var pollJob: Job? = null
        var handled = false

        fun finishAndDismiss() {
            runCatching { dialog.dismiss() }
        }

        blockHandler = {
            if (!blockHandled) {
                blockHandled = true
                Log.d(TAG, "sign-in: Google rejected the embedded WebView")
                toast(
                    activity,
                    "Google blocks sign-in inside apps. Opening “Paste cookies”…",
                    long = true,
                )
                finishAndDismiss()
                Handler(Looper.getMainLooper()).postDelayed({
                    showPasteDialog(activity) { onDone() }
                }, 400L)
            }
        }

        fun processCookie(rawCookie: String, dismiss: Boolean) {
            if (rawCookie.isBlank() || !looksLikeWebLogin(rawCookie)) return
            val normalized = normalizeCookieInput(rawCookie)
            if (normalized.isEmpty()) return
            // Follow the account the sign-in landed on (e.g. /u/5/albums) so the
            // API queries the same Google account that was just signed in.
            detectedAccountIndex?.let { idx ->
                if (idx != accountIndex(activity)) {
                    setAccountIndex(idx, activity)
                    Log.d(TAG, "sign-in: account index set to $idx from landing URL")
                }
            }
            setCookie(normalized, activity)
            setEmail(null, activity)
            toast(activity, "Signed in. Validating…")
            if (dismiss) finishAndDismiss()
            if (!handled) {
                handled = true
                validateAndSaveEmail(activity) { ok, mail ->
                    if (ok) {
                        toast(
                            activity,
                            if (!mail.isNullOrBlank()) "Signed in as $mail" else "Session OK",
                            long = true,
                        )
                    } else {
                        toast(
                            activity,
                            "Cookies captured, but Google rejected the session. Try again or use Paste cookies.",
                            long = true,
                        )
                    }
                    onDone()
                }
            }
        }

        doneBtn.setOnClickListener {
            val raw = CookieManager.getInstance().getCookie("https://photos.google.com") ?: ""
            if (looksLikeWebLogin(raw)) {
                try {
                    CookieManager.getInstance().flush()
                } catch (e: Exception) {
                    Log.d(TAG, "cookie flush failed: ${e.message}")
                }
                processCookie(raw, true)
            } else {
                toast(
                    activity,
                    "Not signed in yet — finish Google sign-in first, or use Paste cookies.",
                    long = true,
                )
            }
        }

        cancelBtn.setOnClickListener { finishAndDismiss() }

        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.BLACK))
            setDimAmount(1.0f)
            setLayout(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT)
            // Make sure no window flag tells the IME this window refuses input,
            // and let the keyboard resize the dialog instead of covering it.
            clearFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
            )
            setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED,
            )
        }

        dialog.setOnShowListener {
            dialog.window?.apply {
                setLayout(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT)
                clearFlags(
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
                )
                setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                        WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED,
                )
            }
            webView.requestFocus(View.FOCUS_DOWN)
        }

        dialog.setOnDismissListener {
            flowActive = false
            pollJob?.cancel()
            runCatching {
                webView.stopLoading()
                webView.loadUrl("about:blank")
                container.removeView(webView)
                webView.destroy()
            }
        }

        try {
            dialog.show()
        } catch (e: Exception) {
            Log.d(TAG, "openWebviewLogin: dialog.show failed: ${e.message}")
            runCatching { webView.destroy() }
            return
        }
        loadLoginPage()

        pollJob = CoroutineScope(Dispatchers.Main).launch {
            while (!handled && dialog.isShowing) {
                delay(2000)
                if (handled || !dialog.isShowing) break
                val onPhotos = currentPageUrl.startsWith("https://photos.google.com")
                val raw = CookieManager.getInstance().getCookie("https://photos.google.com") ?: ""
                if (onPhotos && looksLikeWebLogin(raw)) {
                    try {
                        CookieManager.getInstance().flush()
                    } catch (e: Exception) {
                        Log.d(TAG, "cookie flush failed: ${e.message}")
                    }
                    processCookie(raw, true)
                    break
                }
            }
        }
    }
}
