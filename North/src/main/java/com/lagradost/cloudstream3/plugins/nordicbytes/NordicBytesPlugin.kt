package com.lagradost.cloudstream3.plugins.nordicbytes

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.plugins.PluginManager
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

@CloudstreamPlugin
class NordicBytesPlugin : Plugin() {

    private fun purgeOtherNorthProviders(keepProvider: MainAPI?) {
        try {
            val staleProviders = synchronized(APIHolder.allProviders) {
                APIHolder.allProviders.filter { api ->
                    api !== keepProvider && (
                        api.name.equals("North", ignoreCase = true) ||
                            api.name.equals("NordicBytes", ignoreCase = true) ||
                            api.name.equals("NordicBytesPlugin", ignoreCase = true) ||
                            api.mainUrl.contains("nordicbytes.org", ignoreCase = true)
                        )
                }
            }
            for (stale in staleProviders) {
                try {
                    APIHolder.removePluginMapping(stale)
                } catch (_: Throwable) {
                    synchronized(APIHolder.allProviders) {
                        APIHolder.allProviders.remove(stale)
                    }
                }
            }
            if (keepProvider != null) {
                val existsInAll = synchronized(APIHolder.allProviders) {
                    APIHolder.allProviders.any { it === keepProvider }
                }
                if (!existsInAll) {
                    APIHolder.addPluginMapping(keepProvider)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun deleteLegacyDuplicatePluginFiles(appContext: Context) {
        thread(isDaemon = true) {
            try {
                // 1. Cleanly remove any legacy NordicBytesPlugin record from CloudStream's PluginManager DataStore
                val onlinePlugins = PluginManager.getPluginsOnline()
                val hasNorth = onlinePlugins.any { it.internalName.equals("North", ignoreCase = true) }
                if (hasNorth) {
                    for (pd in onlinePlugins) {
                        if (pd.internalName.equals("NordicBytesPlugin", ignoreCase = true) ||
                            pd.internalName.equals("NordicBytes", ignoreCase = true)
                        ) {
                            try {
                                runBlocking {
                                    PluginManager.deletePlugin(File(pd.filePath))
                                }
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }

                // 2. Also delete any leftover NordicBytesPlugin.cs3 / NordicBytes.cs3 file on disk when North.cs3 exists
                val rootDirs = listOfNotNull(
                    appContext.filesDir,
                    appContext.filesDir?.parentFile
                )
                for (root in rootDirs) {
                    val allCs3 = root.walkTopDown().maxDepth(4).filter {
                        it.isFile && it.name.endsWith(".cs3", ignoreCase = true)
                    }.toList()
                    val hasNorthCs3 = allCs3.any { it.name.equals("North.cs3", ignoreCase = true) }
                    if (hasNorthCs3) {
                        for (file in allCs3) {
                            if (file.name.equals("NordicBytesPlugin.cs3", ignoreCase = true) ||
                                file.name.equals("NordicBytes.cs3", ignoreCase = true)
                            ) {
                                try {
                                    file.delete()
                                } catch (_: Throwable) {
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    override fun load(context: Context) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences("NordicBytesPrefs", Context.MODE_PRIVATE)
        NordicBytesProvider.torrentsCacheDirPath = "${appContext.cacheDir.path}/torrents"
        NordicBytesProvider.northIntroCacheFilePath = "${appContext.cacheDir.path}/north_intro_v58.mp4"
        NordicBytesProvider.isSkipIntrosEnabled = prefs.getBoolean("skip_intros", true)
        NordicBytesProvider.playNorthIntroEnabled = prefs.getBoolean("play_north_intro", true)
        NordicBytesProvider.preferredExternalPlayer = prefs.getString("pref_player", "BUILTIN") ?: "BUILTIN"
        NordicBytesProvider.audioSyncOffsetMs = prefs.getInt("audio_sync_ms", 0).coerceIn(-3000, 3000)
        NordicBytesProvider.preferredAudioLang = prefs.getString("pref_language", "DA") ?: "DA"
        if (prefs.contains("proxy_api_url")) {
            prefs.edit().remove("proxy_api_url").apply()
        }
        NordicBytesProvider.proxyApiBaseUrl = NordicBytesProvider.DEFAULT_PROXY_API_URL.trim().trimEnd('/')
        NorthDebugLogger.init(appContext, NordicBytesProvider.proxyApiBaseUrl)
        NorthPlayerGuard.startActivityLifecycleWatcher(appContext)
        if (prefs.getInt("exo_cache_purged_version", 0) < 580) {
            try {
                File(appContext.cacheDir, "exoplayer").deleteRecursively()
                File(appContext.cacheDir, "http_cache").deleteRecursively()
                File(appContext.cacheDir, "north_intro.mp4").delete()
                File(appContext.cacheDir, "north_intro_v54.mp4").delete()
                File(appContext.cacheDir, "north_intro_v56.mp4").delete()
                File(appContext.cacheDir, "north_intro_v56b.mp4").delete()
                File(appContext.cacheDir, "north_intro_v57.mp4").delete()
                File(appContext.cacheDir, "north_intro_v58.mp4").delete()
            } catch (_: Throwable) {
            }
            prefs.edit().putInt("exo_cache_purged_version", 580).apply()
        }
        NordicBytesProvider.clearNorthRepoLinkCache()
        NordicBytesProvider.purgeStaleExoPlayerSimpleCache()
        NordicBytesProvider.registerNorthSkipApi()
        NordicBytesProvider.ensureLocalProxyServer()
        NordicBytesProvider.precacheNorthIntroAsync()

        // Remove any stale v13 NordicBytesPlugin provider that loaded before North.cs3
        purgeOtherNorthProviders(null)

        val currentProvider = NordicBytesProvider(prefs)
        registerMainAPI(currentProvider)

        // Ensure no other plugin file overwrites our provider after startup
        purgeOtherNorthProviders(currentProvider)
        Handler(Looper.getMainLooper()).postDelayed({
            purgeOtherNorthProviders(currentProvider)
        }, 600L)
        Handler(Looper.getMainLooper()).postDelayed({
            purgeOtherNorthProviders(currentProvider)
        }, 2000L)

        deleteLegacyDuplicatePluginFiles(appContext)

        openSettings = { ctx ->
            var current: Context? = ctx
            var activity: AppCompatActivity? = null
            while (current is ContextWrapper) {
                if (current is AppCompatActivity) {
                    activity = current
                    break
                }
                current = current.baseContext
            }

            val uiContext = activity ?: ctx
            showSettingsDialog(uiContext)
        }
    }

    private fun dp(context: Context, value: Int): Int {
        return (value * context.resources.displayMetrics.density).toInt()
    }

    private fun restartApp(context: Context) {
        val packageManager = context.packageManager
        val intent = packageManager.getLaunchIntentForPackage(context.packageName)
        val componentName = intent?.component
        if (componentName != null) {
            val restartIntent = Intent.makeRestartActivityTask(componentName)
            context.startActivity(restartIntent)
            Runtime.getRuntime().exit(0)
        }
    }

    private fun openApiConnection(urlStr: String, apiToken: String): HttpURLConnection {
        val url = URL(urlStr)
        return (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Authorization", "Bearer $apiToken")
            setRequestProperty("Accept", "application/json")
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
            )
            connectTimeout = 8000
            readTimeout = 8000
        }
    }

    private fun buildConnectedSummary(
        ghostRatio: Boolean,
        freeleechOnly: Boolean,
        hasSeedBridge: Boolean,
        flCount: Int,
        doubleUpCount: Int
    ): String {
        val ghostLabel = if (ghostRatio) "Active (Hidden from peer list, 0 B DL)" else "Disabled"
        val modeLabel = if (freeleechOnly) "100% Freeleech Only" else "All Releases (Freeleech prioritized)"
        val bridgeLabel = if (hasSeedBridge) "Configured" else "Not configured"
        return buildString {
            append("Status: Connected to NordicBytes\n")
            append("Ghost Proxy: $ghostLabel\n")
            append("Feed Filter: $modeLabel\n")
            if (flCount > 0 || doubleUpCount > 0) {
                append("Active Feed: $flCount Freeleech, $doubleUpCount Double Upload\n")
            }
            append("Auto-Seed Bridge: $bridgeLabel")
        }
    }

    private fun fetchLiveUserStats(
        apiToken: String,
        ghostRatio: Boolean,
        freeleechOnly: Boolean,
        hasSeedBridge: Boolean,
        onResult: (String) -> Unit
    ) {
        if (apiToken.isBlank()) {
            onResult(
                "API key required. North needs a NordicBytes account and UNIT3D API token.\n" +
                    "1. Apply at nordicbytes.org/application (see guide below).\n" +
                    "2. Copy your token from Profile -> Settings -> API Key.\n" +
                    "3. Paste it below and tap Save & Restart."
            )
            return
        }

        if (NordicBytesProvider.lastSuccessfulApiTimestamp > 0L) {
            onResult(
                buildConnectedSummary(
                    ghostRatio = ghostRatio,
                    freeleechOnly = freeleechOnly,
                    hasSeedBridge = hasSeedBridge,
                    flCount = NordicBytesProvider.lastObservedFreeleechCount,
                    doubleUpCount = NordicBytesProvider.lastObservedDoubleUpCount
                )
            )
            return
        }

        thread {
            try {
                val encodedToken = URLEncoder.encode(apiToken, "UTF-8")
                val filterUrl = "https://nordicbytes.org/api/torrents/filter?categories[]=1&categories[]=2&perPage=10&api_token=$encodedToken"
                val filterConn = openApiConnection(filterUrl, apiToken)
                val filterCode = filterConn.responseCode
                if (filterCode in 200..299) {
                    val body = BufferedReader(InputStreamReader(filterConn.inputStream)).use { it.readText() }
                    filterConn.disconnect()
                    val root = JSONObject(body)
                    val dataArr = root.optJSONArray("data")
                    var flCount = 0
                    var doubleUpCount = 0
                    if (dataArr != null) {
                        for (i in 0 until dataArr.length()) {
                            val item = dataArr.optJSONObject(i) ?: continue
                            val attrs = item.optJSONObject("attributes") ?: item
                            val fl = attrs.optString("freeleech", "0%")
                            if (fl.isNotBlank() && fl != "0%" && fl != "0") flCount++
                            if (attrs.optBoolean("double_upload", false)) doubleUpCount++
                        }
                    }
                    NordicBytesProvider.lastSuccessfulApiTimestamp = System.currentTimeMillis()
                    val summary = buildConnectedSummary(ghostRatio, freeleechOnly, hasSeedBridge, flCount, doubleUpCount)
                    Handler(Looper.getMainLooper()).post { onResult(summary) }
                } else if (filterCode == 429) {
                    filterConn.disconnect()
                    val summary = buildConnectedSummary(
                        ghostRatio,
                        freeleechOnly,
                        hasSeedBridge,
                        NordicBytesProvider.lastObservedFreeleechCount,
                        NordicBytesProvider.lastObservedDoubleUpCount
                    )
                    Handler(Looper.getMainLooper()).post { onResult(summary) }
                } else {
                    filterConn.disconnect()
                    Handler(Looper.getMainLooper()).post {
                        onResult("API token rejected (HTTP $filterCode). Check your NordicBytes API token.")
                    }
                }
            } catch (e: Exception) {
                Handler(Looper.getMainLooper()).post {
                    onResult("Connection error: ${e.localizedMessage ?: "Could not reach nordicbytes.org"}")
                }
            }
        }
    }

    private fun showSettingsDialog(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences("NordicBytesPrefs", Context.MODE_PRIVATE)
        val currentToken = prefs.getString("api_token", "") ?: ""
        val currentGhostRatio = prefs.getBoolean("ghost_ratio", true)
        val currentFreeleechOnly = prefs.getBoolean("freeleech_only", false)
        val currentSkipIntros = prefs.getBoolean("skip_intros", true)
        val currentPlayNorthIntro = prefs.getBoolean("play_north_intro", true)
        val currentAutoSubtitles = prefs.getBoolean("auto_subtitles", true)
        val currentPrefLanguage = prefs.getString("pref_language", "DA") ?: "DA"
        val currentPrefPlayer = prefs.getString("pref_player", "BUILTIN") ?: "BUILTIN"
        val currentAudioSyncMs = prefs.getInt("audio_sync_ms", 0).coerceIn(-3000, 3000)
        val currentQbitUrl = prefs.getString("qbit_url", "") ?: ""
        val currentQbitUser = prefs.getString("qbit_user", "") ?: ""
        val currentQbitPass = prefs.getString("qbit_pass", "") ?: ""
        val currentDiscordWebhook = prefs.getString("discord_webhook", "") ?: ""

        val outerContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 18), dp(context, 16), dp(context, 18), dp(context, 14))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#070B12"))
                cornerRadius = dp(context, 14).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#1E293B"))
            }
        }

        val subtitle = TextView(context).apply {
            text = "NORTH  ·  V58"
            textSize = 10.5f
            setTextColor(Color.parseColor("#94A3B8"))
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.14f
        }
        outerContainer.addView(subtitle)

        val headerTitle = TextView(context).apply {
            text = "Settings"
            textSize = 20f
            setTextColor(Color.parseColor("#F8FAFC"))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(context, 2), 0, dp(context, 10))
        }
        outerContainer.addView(headerTitle)

        val scrollView = ScrollView(context).apply {
            isFillViewport = false
        }
        val scrollParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        )
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(context, 6))
        }
        scrollView.addView(root)
        outerContainer.addView(scrollView, scrollParams)

        // 1. CONNECTION STATUS
        val statsCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D131F"))
                cornerRadius = dp(context, 10).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#1E293B"))
            }
        }

        val statsHeader = TextView(context).apply {
            text = "Connection"
            textSize = 11.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            typeface = Typeface.DEFAULT_BOLD
        }
        statsCard.addView(statsHeader)

        val statsBody = TextView(context).apply {
            text = "Checking NordicBytes connection..."
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setLineSpacing(dp(context, 2).toFloat(), 1.0f)
            setPadding(0, dp(context, 4), 0, 0)
        }
        statsCard.addView(statsBody)
        root.addView(statsCard)

        val hasBridgeConfigured = currentQbitUrl.isNotBlank() || currentDiscordWebhook.isNotBlank()
        fetchLiveUserStats(currentToken, currentGhostRatio, currentFreeleechOnly, hasBridgeConfigured) { resultText ->
            statsBody.text = resultText
        }

        // 2. ACCOUNT & PRIVACY
        val sectionLabel = TextView(context).apply {
            text = "Account & Proxy"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(context, 12), 0, dp(context, 4))
        }
        root.addView(sectionLabel)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D131F"))
                cornerRadius = dp(context, 10).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#1E293B"))
            }
        }

        val cardTitle = TextView(context).apply {
            text = "NordicBytes API Key"
            textSize = 13f
            setTextColor(Color.parseColor("#F8FAFC"))
            typeface = Typeface.DEFAULT_BOLD
        }
        card.addView(cardTitle)

        val input = EditText(context).apply {
            hint = "Paste UNIT3D API token"
            setHintTextColor(Color.parseColor("#64748B"))
            setText(currentToken)
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 12.5f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine(true)
            setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#070B12"))
                cornerRadius = dp(context, 8).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#334155"))
            }
        }
        val inputParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(context, 6) }
        card.addView(input, inputParams)

        val ghostRatioSwitch = Switch(context).apply {
            text = "Stealth Ghost Proxy (0 B DL, hidden from peer list)"
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 12.5f
            isChecked = currentGhostRatio
            setPadding(0, dp(context, 8), 0, dp(context, 2))
        }
        card.addView(ghostRatioSwitch)

        val freeleechSwitch = Switch(context).apply {
            text = "100% Freeleech Only"
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 12.5f
            isChecked = currentFreeleechOnly
            setPadding(0, dp(context, 6), 0, dp(context, 2))
        }
        card.addView(freeleechSwitch)

        val freeleechNote = TextView(context).apply {
            text = "Fetches live seedboxes locally and leaves the tracker peer list with 0 B downloaded so your IP does not remain listed."
            textSize = 10.5f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        card.addView(freeleechNote)
        root.addView(card)

        // 2B. ACCOUNT SETUP GUIDE
        val guideLabel = TextView(context).apply {
            text = "Account Setup"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(context, 12), 0, dp(context, 4))
        }
        root.addView(guideLabel)

        val guideCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D131F"))
                cornerRadius = dp(context, 10).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#1E293B"))
            }
        }

        val guideTitle = TextView(context).apply {
            text = "How to get a NordicBytes API Key"
            textSize = 12.5f
            setTextColor(Color.parseColor("#F8FAFC"))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(context, 4))
        }
        guideCard.addView(guideTitle)

        val guideSteps = TextView(context).apply {
            text = buildString {
                append("1. Apply at nordicbytes.org/application\n")
                append("   Application text and experience level are public for member vouching. Do not include your real name, address, or personal info.\n")
                append("   Email and proofs are staff-only. Add at least 2 tracker proof screenshots (Screenshot URL + Profile URL) or the application is rejected.\n\n")
                append("2. Copy your API token\n")
                append("   Log in at nordicbytes.org, open Profile -> Settings -> API Key / Security, and copy your UNIT3D token.\n\n")
                append("3. Save in North\n")
                append("   Paste the token above and tap Save & Restart (or search apikey:YOUR_TOKEN).")
            }
            textSize = 10.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setLineSpacing(dp(context, 2).toFloat(), 1.0f)
        }
        guideCard.addView(guideSteps)

        val guideButtonsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
        }
        val guideButtonsParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(context, 8) }

        fun openExternalUrl(urlStr: String) {
            try {
                val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(urlStr)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(browserIntent)
            } catch (_: Exception) {
                Toast.makeText(context, urlStr, Toast.LENGTH_LONG).show()
            }
        }

        val applyBtn = TextView(context).apply {
            text = "Apply on NordicBytes"
            textSize = 11f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(context, 8), dp(context, 8), dp(context, 8), dp(context, 8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0284C7"))
                cornerRadius = dp(context, 8).toFloat()
            }
            setOnClickListener {
                openExternalUrl("https://nordicbytes.org/application")
            }
        }
        val applyBtnParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(context, 4)
        }
        guideButtonsRow.addView(applyBtn, applyBtnParams)

        val loginKeyBtn = TextView(context).apply {
            text = "Log In for API Key"
            textSize = 11f
            setTextColor(Color.parseColor("#E2E8F0"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(context, 8), dp(context, 8), dp(context, 8), dp(context, 8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#162032"))
                cornerRadius = dp(context, 8).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#334155"))
            }
            setOnClickListener {
                openExternalUrl("https://nordicbytes.org/login")
            }
        }
        val loginKeyBtnParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(context, 4)
        }
        guideButtonsRow.addView(loginKeyBtn, loginKeyBtnParams)

        guideCard.addView(guideButtonsRow, guideButtonsParams)
        root.addView(guideCard)

        // 3. PLAYBACK & SUBTITLES
        val prefLabel = TextView(context).apply {
            text = "Playback & Subtitles"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(context, 12), 0, dp(context, 4))
        }
        root.addView(prefLabel)

        val prefCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D131F"))
                cornerRadius = dp(context, 10).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#1E293B"))
            }
        }

        val langTitle = TextView(context).apply {
            text = "Preferred Language"
            textSize = 12.5f
            setTextColor(Color.parseColor("#F8FAFC"))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(context, 6))
        }
        prefCard.addView(langTitle)

        var selectedLang = currentPrefLanguage
        val langRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 4f
        }

        val langOptions = listOf(
            "DA" to "Danish",
            "NORDIC" to "Nordic",
            "EN" to "English",
            "ALL" to "All"
        )

        val langBtnViews = mutableListOf<TextView>()

        fun updateLangBtnStyles() {
            for ((key, btnView) in langBtnViews.zip(langOptions)) {
                val isSel = (btnView.first == selectedLang)
                key.background = GradientDrawable().apply {
                    setColor(if (isSel) Color.parseColor("#0284C7") else Color.parseColor("#070B12"))
                    cornerRadius = dp(context, 6).toFloat()
                    setStroke(dp(context, 1), if (isSel) Color.parseColor("#0EA5E9") else Color.parseColor("#1E293B"))
                }
                key.setTextColor(if (isSel) Color.WHITE else Color.parseColor("#94A3B8"))
            }
        }

        for ((key, labelText) in langOptions) {
            val langBtn = TextView(context).apply {
                text = labelText
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(context, 4), dp(context, 7), dp(context, 4), dp(context, 7))
                setOnClickListener {
                    selectedLang = key
                    updateLangBtnStyles()
                }
            }
            langBtnViews.add(langBtn)
            val btnParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(context, 2), 0, dp(context, 2), 0)
            }
            langRow.addView(langBtn, btnParams)
        }
        updateLangBtnStyles()
        prefCard.addView(langRow)

        val playerTitle = TextView(context).apply {
            text = "Video Player"
            textSize = 12.5f
            setTextColor(Color.parseColor("#F8FAFC"))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(context, 12), 0, dp(context, 6))
        }
        prefCard.addView(playerTitle)

        var selectedPlayer = currentPrefPlayer
        val playerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 4f
        }
        val playerOptions = listOf(
            "BUILTIN" to "Built-in",
            "VLC" to "VLC",
            "MPV" to "MPV",
            "CHOOSER" to "Choose App"
        )
        val playerBtnViews = mutableListOf<TextView>()

        fun updatePlayerBtnStyles() {
            for ((btnView, opt) in playerBtnViews.zip(playerOptions)) {
                val isSel = (opt.first == selectedPlayer)
                btnView.background = GradientDrawable().apply {
                    setColor(if (isSel) Color.parseColor("#0284C7") else Color.parseColor("#070B12"))
                    cornerRadius = dp(context, 6).toFloat()
                    setStroke(dp(context, 1), if (isSel) Color.parseColor("#0EA5E9") else Color.parseColor("#1E293B"))
                }
                btnView.setTextColor(if (isSel) Color.WHITE else Color.parseColor("#94A3B8"))
            }
        }

        for ((key, labelText) in playerOptions) {
            val pBtn = TextView(context).apply {
                text = labelText
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(context, 3), dp(context, 7), dp(context, 3), dp(context, 7))
                setOnClickListener {
                    selectedPlayer = key
                    updatePlayerBtnStyles()
                }
            }
            playerBtnViews.add(pBtn)
            val pParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(context, 2), 0, dp(context, 2), 0)
            }
            playerRow.addView(pBtn, pParams)
        }
        updatePlayerBtnStyles()
        prefCard.addView(playerRow)

        val playerHint = TextView(context).apply {
            text = "VLC or MPV recommended for 4K BluRay, Dolby Vision, and DTS/TrueHD tracks."
            textSize = 10f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(context, 4), 0, 0)
        }
        prefCard.addView(playerHint)

        var selectedAudioSyncMs = currentAudioSyncMs

        fun formatAudioSyncText(ms: Int): String {
            return when {
                ms < 0 -> "Audio Sync: $ms ms (Earlier)"
                ms > 0 -> "Audio Sync: +$ms ms (Later)"
                else -> "Audio Sync: 0 ms (Default)"
            }
        }

        val syncTitle = TextView(context).apply {
            text = formatAudioSyncText(selectedAudioSyncMs)
            textSize = 12.5f
            setTextColor(Color.parseColor("#F8FAFC"))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(context, 12), 0, dp(context, 6))
        }
        prefCard.addView(syncTitle)

        val syncRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 5f
        }
        val syncSteps = listOf(
            -500 to "-500",
            -100 to "-100",
            0 to "Reset",
            100 to "+100",
            500 to "+500"
        )
        for ((delta, btnLabel) in syncSteps) {
            val sBtn = TextView(context).apply {
                text = btnLabel
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(if (delta == 0) Color.parseColor("#E2E8F0") else Color.parseColor("#CBD5E1"))
                setPadding(dp(context, 2), dp(context, 7), dp(context, 2), dp(context, 7))
                background = GradientDrawable().apply {
                    setColor(if (delta == 0) Color.parseColor("#162032") else Color.parseColor("#070B12"))
                    cornerRadius = dp(context, 6).toFloat()
                    setStroke(dp(context, 1), Color.parseColor("#1E293B"))
                }
                setOnClickListener {
                    selectedAudioSyncMs = if (delta == 0) {
                        0
                    } else {
                        (selectedAudioSyncMs + delta).coerceIn(-3000, 3000)
                    }
                    syncTitle.text = formatAudioSyncText(selectedAudioSyncMs)
                }
            }
            val sParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(context, 2), 0, dp(context, 2), 0)
            }
            syncRow.addView(sBtn, sParams)
        }
        prefCard.addView(syncRow)

        val syncHint = TextView(context).apply {
            text = "Negative (-) moves voices earlier if Danish audio is behind. Works in Built-in and external players."
            textSize = 10f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(context, 4), 0, 0)
        }
        prefCard.addView(syncHint)

        val playNorthIntroSwitch = Switch(context).apply {
            text = "Play North studio intro before playback"
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 12.5f
            isChecked = currentPlayNorthIntro
            setPadding(0, dp(context, 10), 0, dp(context, 2))
        }
        prefCard.addView(playNorthIntroSwitch)

        val skipIntroSwitch = Switch(context).apply {
            text = "Skip recap, intro & credits buttons"
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 12.5f
            isChecked = currentSkipIntros
            setPadding(0, dp(context, 6), 0, dp(context, 2))
        }
        prefCard.addView(skipIntroSwitch)

        val autoSubsSwitch = Switch(context).apply {
            text = "Auto-load Danish, Nordic & English subtitles"
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 12.5f
            isChecked = currentAutoSubtitles
            setPadding(0, dp(context, 6), 0, dp(context, 2))
        }
        prefCard.addView(autoSubsSwitch)

        root.addView(prefCard)

        // 4. AUTO-SEED BRIDGE
        val seedLabel = TextView(context).apply {
            text = "Auto-Seed Bridge (Optional)"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(context, 12), 0, dp(context, 4))
        }
        root.addView(seedLabel)

        val seedCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D131F"))
                cornerRadius = dp(context, 10).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#1E293B"))
            }
        }

        val seedDesc = TextView(context).apply {
            text = "Forward played torrents to your qBittorrent WebUI or webhook so they seed automatically."
            textSize = 10.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(context, 6))
        }
        seedCard.addView(seedDesc)

        fun createStyledInput(hintText: String, currentVal: String, isPassword: Boolean = false): EditText {
            return EditText(context).apply {
                hint = hintText
                setHintTextColor(Color.parseColor("#64748B"))
                setText(currentVal)
                setTextColor(Color.parseColor("#F8FAFC"))
                textSize = 12f
                inputType = if (isPassword) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                }
                setSingleLine(true)
                setPadding(dp(context, 10), dp(context, 7), dp(context, 10), dp(context, 7))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#070B12"))
                    cornerRadius = dp(context, 8).toFloat()
                    setStroke(dp(context, 1), Color.parseColor("#334155"))
                }
            }
        }

        val qbitUrlInput = createStyledInput("qBittorrent WebUI URL (e.g. https://seedbox.host:8080)", currentQbitUrl)
        val qbitUserInput = createStyledInput("qBittorrent Username", currentQbitUser)
        val qbitPassInput = createStyledInput("qBittorrent Password", currentQbitPass, isPassword = true)
        val webhookInput = createStyledInput("Or Webhook URL (Discord / Autobrr / n8n)", currentDiscordWebhook)

        fun newFieldParams(): LinearLayout.LayoutParams {
            return LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(context, 5) }
        }

        seedCard.addView(qbitUrlInput, newFieldParams())
        seedCard.addView(qbitUserInput, newFieldParams())
        seedCard.addView(qbitPassInput, newFieldParams())
        seedCard.addView(webhookInput, newFieldParams())

        root.addView(seedCard)

        // 4B. DIAGNOSTICS
        val diagLabel = TextView(context).apply {
            text = "Diagnostics"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(context, 12), 0, dp(context, 4))
        }
        root.addView(diagLabel)

        val diagCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D131F"))
                cornerRadius = dp(context, 10).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#1E293B"))
            }
        }

        val diagStatusText = TextView(context).apply {
            text = "Tracker Status:\n${NordicBytesProvider.getLastTrackerDiagnosticSummary()}"
            textSize = 10.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setLineSpacing(dp(context, 2).toFloat(), 1.0f)
            setPadding(0, 0, 0, dp(context, 8))
        }
        diagCard.addView(diagStatusText)

        val diagButtonsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
        }

        val resetSessionsBtn = TextView(context).apply {
            text = "Reset TorrServer"
            textSize = 11f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(context, 8), dp(context, 8), dp(context, 8), dp(context, 8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#162032"))
                cornerRadius = dp(context, 8).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#334155"))
            }
            setOnClickListener {
                thread(isDaemon = true) {
                    NordicBytesProvider.forceResetAllSessionsAndTorrServer()
                    Handler(Looper.getMainLooper()).post {
                        diagStatusText.text = "Tracker Status:\nSessions and TorrServer cache cleared."
                        Toast.makeText(context.applicationContext, "Sessions & TorrServer reset", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        diagButtonsRow.addView(
            resetSessionsBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(context, 4)
            }
        )

        val copyLogBtn = TextView(context).apply {
            text = "Copy Debug Log"
            textSize = 11f
            setTextColor(Color.parseColor("#E2E8F0"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(context, 8), dp(context, 8), dp(context, 8), dp(context, 8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#162032"))
                cornerRadius = dp(context, 8).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#334155"))
            }
            setOnClickListener {
                try {
                    val logText = buildString {
                        append("=== North v58 Debug Log ===\n")
                        append(NordicBytesProvider.getLastTrackerDiagnosticSummary()).append("\n\n")
                        append(NorthDebugLogger.getRecentLines(120).joinToString("\n"))
                    }
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("North Debug Log", logText))
                    Toast.makeText(context.applicationContext, "Debug log copied to clipboard", Toast.LENGTH_SHORT).show()
                } catch (_: Throwable) {
                    Toast.makeText(context.applicationContext, "Could not copy debug log", Toast.LENGTH_SHORT).show()
                }
            }
        }
        diagButtonsRow.addView(
            copyLogBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(context, 4)
            }
        )

        diagCard.addView(diagButtonsRow)
        root.addView(diagCard)

        var dialogInstance: AlertDialog? = null

        // 5. FOOTER ACTIONS
        val footerContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(context, 10), 0, 0)
        }

        val saveBtn = TextView(context).apply {
            text = "Save & Restart"
            textSize = 13.5f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(context, 14), dp(context, 11), dp(context, 14), dp(context, 11))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0284C7"))
                cornerRadius = dp(context, 9).toFloat()
            }
            setOnClickListener {
                val token = input.text.toString().trim()
                prefs.edit()
                    .putString("api_token", token)
                    .putBoolean("ghost_ratio", ghostRatioSwitch.isChecked)
                    .putBoolean("freeleech_only", freeleechSwitch.isChecked)
                    .putBoolean("play_north_intro", playNorthIntroSwitch.isChecked)
                    .putBoolean("skip_intros", skipIntroSwitch.isChecked)
                    .putBoolean("auto_subtitles", autoSubsSwitch.isChecked)
                    .putString("pref_language", selectedLang)
                    .putString("pref_player", selectedPlayer)
                    .putInt("audio_sync_ms", selectedAudioSyncMs)
                    .remove("proxy_api_url")
                    .putString("qbit_url", qbitUrlInput.text.toString().trim().trimEnd('/'))
                    .putString("qbit_user", qbitUserInput.text.toString().trim())
                    .putString("qbit_pass", qbitPassInput.text.toString().trim())
                    .putString("discord_webhook", webhookInput.text.toString().trim())
                    .commit()
                NordicBytesProvider.playNorthIntroEnabled = playNorthIntroSwitch.isChecked
                NordicBytesProvider.preferredExternalPlayer = selectedPlayer
                NordicBytesProvider.audioSyncOffsetMs = selectedAudioSyncMs
                NordicBytesProvider.preferredAudioLang = selectedLang
                NordicBytesProvider.proxyApiBaseUrl = NordicBytesProvider.DEFAULT_PROXY_API_URL.trim().trimEnd('/')
                NorthDebugLogger.updateUploadBaseUrl(NordicBytesProvider.proxyApiBaseUrl)
                NordicBytesProvider.precacheNorthIntroAsync()
                NordicBytesProvider.clearCaches()
                Toast.makeText(context, "Settings saved. Restarting...", Toast.LENGTH_SHORT).show()
                try {
                    dialogInstance?.dismiss()
                } catch (_: Exception) {
                }
                restartApp(context)
            }
        }
        footerContainer.addView(
            saveBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val secondaryRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
        }
        val secondaryRowParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(context, 6) }

        val clearBtn = TextView(context).apply {
            text = "Clear API Key"
            textSize = 12f
            setTextColor(Color.parseColor("#F87171"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(context, 10), dp(context, 9), dp(context, 10), dp(context, 9))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D131F"))
                cornerRadius = dp(context, 8).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#1E293B"))
            }
            setOnClickListener {
                prefs.edit().remove("api_token").commit()
                NordicBytesProvider.clearCaches()
                input.setText("")
                Toast.makeText(context, "API Key cleared", Toast.LENGTH_SHORT).show()
            }
        }
        val clearBtnParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(context, 4)
        }
        secondaryRow.addView(clearBtn, clearBtnParams)

        val cancelBtn = TextView(context).apply {
            text = "Close"
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(context, 10), dp(context, 9), dp(context, 10), dp(context, 9))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D131F"))
                cornerRadius = dp(context, 8).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#1E293B"))
            }
            setOnClickListener {
                try {
                    dialogInstance?.dismiss()
                } catch (_: Exception) {
                }
            }
        }
        val cancelBtnParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(context, 4)
        }
        secondaryRow.addView(cancelBtn, cancelBtnParams)
        footerContainer.addView(secondaryRow, secondaryRowParams)

        outerContainer.addView(
            footerContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        try {
            if (context is AppCompatActivity && (context.isFinishing || context.isDestroyed)) {
                return
            }
            dialogInstance = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setView(outerContainer)
                .create()
            dialogInstance?.window?.setBackgroundDrawableResource(android.R.color.transparent)
            dialogInstance?.show()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
