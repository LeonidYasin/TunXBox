package io.nekohasekai.sagernet.ui.diagnostics

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import java.util.WeakHashMap
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.ui.MainActivityTv
import io.nekohasekai.sagernet.ui.tv.MainBrowseFragment
import io.nekohasekai.sagernet.ui.tv.TvOverlayPreferences
import io.nekohasekai.sagernet.ui.tv.TvUiPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Tracks the active foreground UI activity in the main process so local MCP tools can inspect
 * live UI/dialog state, render screenshots of the app window + open dialogs, and trigger UI
 * actions on the main thread without leaking Activity references.
 */
object DiagnosticUiBridge {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val registered = AtomicBoolean(false)

    @Volatile
    private var topActivityRef: WeakReference<Activity>? = null
    private val hookedActivities = WeakHashMap<Activity, Boolean>()

    @Volatile
    private var lastFocusKey: String? = null

    fun register(application: Application) {
        if (!registered.compareAndSet(false, true)) return
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                topActivityRef = WeakReference(activity)
                installActivityTelemetry(activity)
                DiagnosticTimeline.recordAsync("UI_ACTIVITY", "CREATED", detail = activity.javaClass.simpleName, process = "ui")
            }

            override fun onActivityStarted(activity: Activity) {
                topActivityRef = WeakReference(activity)
                installActivityTelemetry(activity)
            }

            override fun onActivityResumed(activity: Activity) {
                topActivityRef = WeakReference(activity)
                DiagnosticTimeline.recordAsync("UI_ACTIVITY", "RESUMED", detail = activity.javaClass.simpleName, process = "ui")
            }

            override fun onActivityPaused(activity: Activity) {
                DiagnosticTimeline.recordAsync("UI_ACTIVITY", "PAUSED", detail = activity.javaClass.simpleName, process = "ui")
            }
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) {
                hookedActivities.remove(activity)
                if (topActivityRef?.get() === activity) {
                    topActivityRef = null
                }
            }
        })
    }

    private fun installActivityTelemetry(activity: Activity) {
        if (hookedActivities.put(activity, true) != null) return
        val actName = activity.javaClass.simpleName

        val existingCallback = activity.window?.callback
        if (existingCallback != null && existingCallback !is TelemetryWindowCallback) {
            activity.window.callback = TelemetryWindowCallback(activity, existingCallback)
        }

        if (activity is FragmentActivity) {
            activity.supportFragmentManager.registerFragmentLifecycleCallbacks(
                object : FragmentManager.FragmentLifecycleCallbacks() {
                    override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
                        val stage = if (f is DialogFragment) "UI_DIALOG" else "UI_FRAGMENT"
                        DiagnosticTimeline.recordAsync(stage, "SHOWN", detail = "$actName:${f.javaClass.simpleName}", process = "ui")
                    }

                    override fun onFragmentStopped(fm: FragmentManager, f: Fragment) {
                        if (f is DialogFragment) {
                            DiagnosticTimeline.recordAsync("UI_DIALOG", "CLOSED", detail = "$actName:${f.javaClass.simpleName}", process = "ui")
                        }
                    }
                },
                true,
            )
        }

        runCatching {
            val decor = activity.window?.decorView ?: return@runCatching
            decor.viewTreeObserver.addOnGlobalFocusChangeListener(
                ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus ->
                    if (newFocus == null) return@OnGlobalFocusChangeListener
                    val summary = describeTargetView(activity, newFocus)
                    val key = "$actName:$summary"
                    if (key != lastFocusKey) {
                        lastFocusKey = key
                        DiagnosticTimeline.recordAsync("UI_FOCUS", actName, detail = summary, process = "ui")
                    }
                },
            )
        }
    }

    private fun describeTargetView(activity: Activity, view: View?): String {
        if (view == null) return "none"
        val idName = if (view.id != View.NO_ID) {
            runCatching { activity.resources.getResourceEntryName(view.id) }.getOrDefault(view.id.toString())
        } else {
            "no-id"
        }
        val text = extractFirstText(view)?.take(60).orEmpty()
        val cls = view.javaClass.simpleName
        return if (text.isNotEmpty()) "$cls#$idName [$text]" else "$cls#$idName"
    }

    private class TelemetryWindowCallback(
        private val activity: Activity,
        private val delegate: Window.Callback,
    ) : Window.Callback by delegate {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val keyName = KeyEvent.keyCodeToString(event.keyCode)
                val focusDesc = describeTargetView(activity, activity.currentFocus)
                DiagnosticTimeline.recordAsync(
                    stage = "UI_KEY",
                    code = keyName,
                    detail = "${activity.javaClass.simpleName} -> $focusDesc",
                    process = "ui",
                )
            }
            return delegate.dispatchKeyEvent(event)
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                val focusDesc = describeTargetView(activity, activity.currentFocus)
                DiagnosticTimeline.recordAsync(
                    stage = "UI_TAP",
                    code = activity.javaClass.simpleName,
                    detail = "(${event.x.toInt()},${event.y.toInt()}) focus=$focusDesc",
                    process = "ui",
                )
            }
            return delegate.dispatchTouchEvent(event)
        }
    }

    fun getUiState(appContext: Context): JSONObject {
        return onMainSync(appContext) { activity ->
            val act = activity
            val roots = if (act != null) visibleRoots(act) else emptyList()
            val dialogs = JSONArray()
            val baseDecor = act?.window?.decorView
            roots.filter { it !== baseDecor }.forEach { root ->
                dialogs.put(describeRootDialog(root))
            }
            val focused = roots.lastOrNull()?.findFocus()
            JSONObject().apply {
                put("foregroundAvailable", act != null && !act.isFinishing && !act.isDestroyed)
                put("resumedActivity", act?.javaClass?.name ?: JSONObject.NULL)
                put("uiMode", if (TvUiPreferences.phoneMode) "phone" else "tv")
                put("selectedGroupId", DataStore.selectedGroup)
                put("selectedProfileId", DataStore.selectedProxy)
                put("tvOverlayMode", TvOverlayPreferences.mode.id)
                put("overlayPermissionGranted", TvOverlayPreferences.canDrawSystemOverlays(appContext))
                put("windowCount", roots.size)
                put("openDialogs", dialogs)
                put("focusedViewClass", focused?.javaClass?.simpleName ?: JSONObject.NULL)
                put("focusedViewText", extractFirstText(focused) ?: JSONObject.NULL)
                put(
                    "supportedActions",
                    JSONArray(
                        listOf(
                            "open_home",
                            "open_settings",
                            "open_lan_mcp",
                            "open_cli",
                            "open_diagnostics",
                            "open_byedpi_dialog",
                            "open_tv_overlay_dialog",
                            "open_auto_failover_dialog",
                            "open_app_update",
                            "open_all_functions",
                            "open_profile_actions",
                            "open_group_actions",
                            "click_tv_tile",
                            "dpad",
                            "dialog_click",
                            "dismiss_dialog",
                            "refresh_ui",
                            "switch_ui_mode",
                        )
                    ),
                )
            }
        }
    }

    fun captureScreenshot(appContext: Context): JSONObject {
        return onMainSync(appContext) { activity ->
            if (activity == null || activity.isFinishing || activity.isDestroyed) {
                return@onMainSync JSONObject().put("error", "No active foreground TunXBox Activity to capture")
            }
            val roots = visibleRoots(activity).filter { it.width > 0 && it.height > 0 }
            if (roots.isEmpty()) {
                return@onMainSync JSONObject().put("error", "Activity window is not laid out yet")
            }
            val base = roots.first()
            val srcW = base.width.coerceAtLeast(1)
            val srcH = base.height.coerceAtLeast(1)
            val fullBmp = Bitmap.createBitmap(srcW, srcH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(fullBmp)
            canvas.drawColor(Color.rgb(15, 23, 42))

            val baseLoc = IntArray(2)
            base.getLocationOnScreen(baseLoc)
            roots.forEachIndexed { idx, root ->
                canvas.save()
                if (idx > 0) {
                    // Dim backdrop slightly for dialog layers
                    canvas.drawColor(Color.argb(120, 0, 0, 0))
                    val loc = IntArray(2)
                    root.getLocationOnScreen(loc)
                    canvas.translate((loc[0] - baseLoc[0]).toFloat(), (loc[1] - baseLoc[1]).toFloat())
                }
                root.draw(canvas)
                canvas.restore()
            }

            val maxW = 1280
            val outBmp = if (srcW > maxW) {
                val scaledH = ((srcH.toLong() * maxW) / srcW).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(fullBmp, maxW, scaledH, true).also {
                    if (it !== fullBmp) fullBmp.recycle()
                }
            } else {
                fullBmp
            }
            val pngBytes = ByteArrayOutputStream().use { bos ->
                outBmp.compress(Bitmap.CompressFormat.PNG, 95, bos)
                bos.toByteArray()
            }
            val w = outBmp.width
            val h = outBmp.height
            outBmp.recycle()

            JSONObject().apply {
                put("activity", activity.javaClass.simpleName)
                put("windowCount", roots.size)
                put("width", w)
                put("height", h)
                put("mimeType", "image/png")
                put("_mcp_image_base64", Base64.encodeToString(pngBytes, Base64.NO_WRAP))
            }
        }
    }

    fun performAction(appContext: Context, action: String, arg: String?, index: Int): JSONObject {
        return onMainSync(appContext) { activity ->
            when (action) {
                "switch_ui_mode" -> {
                    val targetPhone = when (arg?.lowercase()) {
                        "phone" -> true
                        "tv" -> false
                        else -> !TvUiPreferences.phoneMode
                    }
                    TvUiPreferences.phoneMode = targetPhone
                    val targetCls = if (targetPhone) MainActivity::class.java else MainActivityTv::class.java
                    val intent = Intent(appContext, targetCls).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        if (targetPhone) putExtra("force_phone_mode", true)
                    }
                    appContext.startActivity(intent)
                    return@onMainSync JSONObject().put("action", action).put("uiMode", if (targetPhone) "phone" else "tv").put("accepted", true)
                }
                "open_home" -> {
                    val targetCls = if (TvUiPreferences.phoneMode) MainActivity::class.java else MainActivityTv::class.java
                    val intent = Intent(appContext, targetCls).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    appContext.startActivity(intent)
                    return@onMainSync JSONObject().put("action", action).put("accepted", true)
                }
                "open_cli" -> {
                    val intent = Intent(appContext, CliConsoleActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    appContext.startActivity(intent)
                    return@onMainSync JSONObject().put("action", action).put("accepted", true)
                }
                "open_lan_mcp", "open_settings" -> {
                    val targetId = if (action == "open_lan_mcp") R.id.nav_remote_diagnostics else R.id.nav_settings
                    val act = activity
                    if (act is MainActivity) {
                        act.displayFragmentWithId(targetId)
                        return@onMainSync JSONObject().put("action", action).put("accepted", true)
                    }
                    if (act != null && !act.isFinishing && !act.isDestroyed) {
                        val tvFrag = (act as? FragmentActivity)?.supportFragmentManager?.findFragmentById(R.id.tv_container) as? MainBrowseFragment
                        if (tvFrag != null && tvFrag.performMcpUiAction(action, -1L)) {
                            return@onMainSync JSONObject().put("action", action).put("accepted", true)
                        }
                    }
                    val fallback = Intent(appContext, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        putExtra("tv_tools", true)
                        putExtra("tv_destination", targetId)
                    }
                    appContext.startActivity(fallback)
                    return@onMainSync JSONObject().put("action", action).put("accepted", true)
                }
            }

            if (activity == null || activity.isFinishing || activity.isDestroyed) {
                return@onMainSync JSONObject().put("accepted", false).put("error", "No active foreground Activity")
            }

            when (action) {
                "dpad" -> {
                    val code = when (arg?.uppercase()) {
                        "UP", "DPAD_UP" -> KeyEvent.KEYCODE_DPAD_UP
                        "DOWN", "DPAD_DOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
                        "LEFT", "DPAD_LEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
                        "RIGHT", "DPAD_RIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
                        "CENTER", "DPAD_CENTER", "ENTER", "OK" -> KeyEvent.KEYCODE_DPAD_CENTER
                        "BACK" -> KeyEvent.KEYCODE_BACK
                        "MENU" -> KeyEvent.KEYCODE_MENU
                        "PLAY_PAUSE" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                        else -> throw IllegalArgumentException("Unsupported dpad key: $arg")
                    }
                    val targetRoot = visibleRoots(activity).lastOrNull() ?: activity.window.decorView
                    targetRoot.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                    targetRoot.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                    JSONObject().put("action", action).put("keyCode", code).put("accepted", true)
                }
                "dismiss_dialog" -> {
                    val targetRoot = visibleRoots(activity).lastOrNull() ?: activity.window.decorView
                    targetRoot.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
                    targetRoot.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
                    JSONObject().put("action", action).put("accepted", true)
                }
                "dialog_click" -> {
                    val roots = visibleRoots(activity)
                    val base = activity.window.decorView
                    val dialogRoot = roots.lastOrNull { it !== base }
                        ?: return@onMainSync JSONObject().put("accepted", false).put("error", "No open dialog found")
                    val clicked = when (arg?.lowercase()) {
                        "positive" -> dialogRoot.findViewById<View>(android.R.id.button1)?.performClick() ?: false
                        "negative" -> dialogRoot.findViewById<View>(android.R.id.button2)?.performClick() ?: false
                        "neutral" -> dialogRoot.findViewById<View>(android.R.id.button3)?.performClick() ?: false
                        "item", null, "" -> {
                            val lv = findFirstListView(dialogRoot)
                                ?: return@onMainSync JSONObject().put("accepted", false).put("error", "No ListView in dialog")
                            val count = lv.adapter?.count ?: 0
                            require(index in 0 until count) { "Dialog item index $index out of bounds (0..${count - 1})" }
                            val child = lv.getChildAt(index - lv.firstVisiblePosition)
                            lv.performItemClick(child ?: lv, index, lv.adapter.getItemId(index))
                        }
                        else -> throw IllegalArgumentException("Unsupported dialog_click target: $arg")
                    }
                    JSONObject().put("action", action).put("accepted", clicked)
                }
                else -> {
                    val tvFrag = (activity as? FragmentActivity)?.supportFragmentManager?.findFragmentById(R.id.tv_container) as? MainBrowseFragment
                    if (tvFrag == null) {
                        return@onMainSync JSONObject().put("accepted", false).put("error", "MainBrowseFragment is not active")
                    }
                    val idArg = arg?.toLongOrNull() ?: -1L
                    val handled = tvFrag.performMcpUiAction(action, idArg)
                    JSONObject().put("action", action).put("accepted", handled)
                }
            }
        }
    }

    private fun onMainSync(appContext: Context, block: (Activity?) -> JSONObject): JSONObject {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching { block(topActivityRef?.get()) }
                .getOrElse { JSONObject().put("error", it.message ?: it.javaClass.simpleName) }
        }
        val ref = AtomicReference<JSONObject>()
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                ref.set(block(topActivityRef?.get()))
            } catch (t: Throwable) {
                ref.set(JSONObject().put("error", DiagnosticLogRedactor.redactLine(t.message ?: t.javaClass.simpleName)))
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(5, TimeUnit.SECONDS)) {
            return JSONObject().put("error", "Timed out waiting for UI thread")
        }
        return ref.get() ?: JSONObject().put("error", "UI execution produced no result")
    }

    private fun visibleRoots(activity: Activity): List<View> {
        val fromWm = runCatching {
            val wmClass = Class.forName("android.view.WindowManagerGlobal")
            val wmInstance = wmClass.getMethod("getInstance").invoke(null)
            val mViewsField = wmClass.getDeclaredField("mViews").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (mViewsField.get(wmInstance) as? List<View>)
                ?.filter { it.isAttachedToWindow && it.visibility == View.VISIBLE }
        }.getOrNull()
        if (!fromWm.isNullOrEmpty()) return fromWm
        return listOfNotNull(activity.window?.decorView?.takeIf { it.isAttachedToWindow })
    }

    private fun describeRootDialog(root: View): JSONObject {
        val texts = mutableListOf<String>()
        collectTexts(root, texts, limit = 16)
        val buttons = JSONArray()
        listOf(
            "positive" to android.R.id.button1,
            "negative" to android.R.id.button2,
            "neutral" to android.R.id.button3,
        ).forEach { (key, id) ->
            val btn = root.findViewById<Button>(id)
            if (btn != null && btn.visibility == View.VISIBLE) {
                buttons.put(JSONObject().put("role", key).put("text", btn.text?.toString().orEmpty()))
            }
        }
        val items = JSONArray()
        findFirstListView(root)?.adapter?.let { adapter ->
            for (i in 0 until minOf(adapter.count, 30)) {
                items.put(adapter.getItem(i)?.toString().orEmpty())
            }
        }
        return JSONObject().apply {
            put("texts", JSONArray(texts))
            put("buttons", buttons)
            put("items", items)
        }
    }

    private fun findFirstListView(view: View): ListView? {
        if (view is ListView && view.visibility == View.VISIBLE) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findFirstListView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun collectTexts(view: View, out: MutableList<String>, limit: Int) {
        if (out.size >= limit || view.visibility != View.VISIBLE) return
        if (view is TextView && view !is Button) {
            val t = view.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) out += t
        }
        if (view is ViewGroup && view !is ListView) {
            for (i in 0 until view.childCount) {
                collectTexts(view.getChildAt(i), out, limit)
            }
        }
    }

    private fun extractFirstText(view: View?): String? {
        if (view == null) return null
        val out = mutableListOf<String>()
        collectTexts(view, out, limit = 3)
        return out.joinToString(" | ").takeIf { it.isNotBlank() }
    }

    const val EXTRA_MCP_INSTALL_APK_PATH = "mcp_install_apk_path"

    fun launchApkInstaller(apkFile: java.io.File): Boolean {
        val ctx = SagerNet.application
        val res = onMainSync(ctx) { act ->
            if (act != null && !act.isFinishing && !act.isDestroyed) {
                io.nekohasekai.sagernet.ui.update.GitHubUpdater(act).install(act, apkFile)
            } else {
                val targetCls = if (TvUiPreferences.phoneMode) MainActivity::class.java else MainActivityTv::class.java
                val intent = Intent(ctx, targetCls).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(EXTRA_MCP_INSTALL_APK_PATH, apkFile.absolutePath)
                }
                ctx.startActivity(intent)
            }
            JSONObject().put("launched", true)
        }
        return res.optBoolean("launched", false)
    }
}
