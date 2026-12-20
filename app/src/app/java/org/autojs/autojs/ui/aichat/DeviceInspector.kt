package org.autojs.autojs.ui.aichat

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import org.autojs.autojs.core.accessibility.AccessibilityService
import org.autojs.autojs.runtime.api.WrappedShizuku
import org.autojs.autojs.util.RootUtils
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

object DeviceInspector {

    @Volatile
    private var cachedRootCheck: Boolean? = null

    fun isRooted(): Boolean {
        cachedRootCheck?.let { return it }
        val viaAutoJs = runCatching { RootUtils.isRootAvailable() }.getOrDefault(false)
        val result = if (viaAutoJs) {
            true
        } else {
            val test = runShell("id", useRoot = true, timeoutSec = 5)
            test.exitCode == 0 && test.stdout.contains("uid=0")
        }
        cachedRootCheck = result
        return result
    }

    fun isShizukuOperational(): Boolean =
        runCatching { WrappedShizuku.isOperational() }.getOrDefault(false)

    fun isAccessibilityRunning(): Boolean =
        AccessibilityService.instance != null

    fun getScreenMetrics(context: Context): Triple<Int, Int, Int> {
        val wm = context.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi)
    }

    fun getForegroundInfo(): Pair<String, String> {
        val a11yPkg = runCatching {
            AccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()
        }.getOrNull().orEmpty()
        if (isRooted()) {
            val res = runShell("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | head -n 4", useRoot = true, timeoutSec = 5)
            if (res.exitCode == 0 && res.stdout.isNotBlank()) {
                return Pair(a11yPkg.ifEmpty { "unknown" }, res.stdout.trim())
            }
        }
        return Pair(a11yPkg.ifEmpty { "unknown" }, "")
    }

    fun getDeviceInfoJson(context: Context): JSONObject {
        val (w, h, dpi) = getScreenMetrics(context)
        val rooted = isRooted()
        val shizuku = isShizukuOperational()
        val a11y = isAccessibilityRunning()
        val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val (fgPkg, fgFocus) = getForegroundInfo()
        return JSONObject()
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("device", Build.DEVICE)
            .put("android_version", Build.VERSION.RELEASE)
            .put("sdk_int", Build.VERSION.SDK_INT)
            .put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
            .put("screen_width", w)
            .put("screen_height", h)
            .put("density_dpi", dpi)
            .put("is_rooted", rooted)
            .put("shizuku_operational", shizuku)
            .put("accessibility_running", a11y)
            .put("screen_interactive", pm.isInteractive)
            .put("foreground_package", fgPkg)
            .put("foreground_focus", fgFocus)
    }

    fun formatHumanSummary(context: Context): String {
        val j = getDeviceInfoJson(context)
        return buildString {
            appendLine("Device: ${j.optString("manufacturer")} ${j.optString("model")} (Android ${j.optString("android_version")}, API ${j.optInt("sdk_int")})")
            appendLine("Screen: ${j.optInt("screen_width")}x${j.optInt("screen_height")} @ ${j.optInt("density_dpi")}dpi")
            appendLine("Root Access: ${if (j.optBoolean("is_rooted")) "YES (su available)" else "NO"}")
            appendLine("Shizuku: ${if (j.optBoolean("shizuku_operational")) "ACTIVE" else "INACTIVE"}")
            appendLine("Accessibility: ${if (j.optBoolean("accessibility_running")) "RUNNING" else "NOT RUNNING"}")
        }.trim()
    }

    fun listInstalledApps(context: Context, query: String = "", limit: Int = 80): JSONArray {
        val pm = context.applicationContext.packageManager
        val q = query.trim().lowercase()
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = pm.queryIntentActivities(intent, 0)
        val seen = HashSet<String>()
        val results = mutableListOf<Pair<String, String>>()
        for (ri in activities) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (!seen.add(pkg)) continue
            val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
            if (q.isEmpty() || label.lowercase().contains(q) || pkg.lowercase().contains(q)) {
                results.add(Pair(label, pkg))
            }
        }
        // Also search non-launcher packages if a specific query found few matches
        if (q.isNotEmpty() && results.size < 10) {
            @Suppress("DEPRECATION")
            val allPkgs = runCatching { pm.getInstalledApplications(PackageManager.GET_META_DATA) }.getOrDefault(emptyList())
            for (ai in allPkgs) {
                val pkg = ai.packageName ?: continue
                if (!seen.add(pkg)) continue
                val label = runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(pkg)
                if (label.lowercase().contains(q) || pkg.lowercase().contains(q)) {
                    results.add(Pair(label, pkg))
                }
            }
        }
        val arr = JSONArray()
        results.sortedBy { it.first.lowercase() }.take(limit).forEach { (label, pkg) ->
            arr.put(JSONObject().put("label", label).put("package", pkg))
        }
        return arr
    }

    fun dumpUiTree(maxNodes: Int = 160): String {
        val service = AccessibilityService.instance
        val root = service?.rootInActiveWindow
        if (root != null) {
            val sb = StringBuilder()
            sb.appendLine("foreground_package=${root.packageName ?: "unknown"}")
            var count = 0
            fun walk(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || count >= maxNodes) return
                val text = node.text?.toString()?.replace("\n", " ")?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.replace("\n", " ")?.trim().orEmpty()
                val id = node.viewIdResourceName?.substringAfter(":id/", node.viewIdResourceName ?: "").orEmpty()
                val cls = node.className?.toString()?.substringAfterLast('.').orEmpty()
                val clickable = node.isClickable
                val editable = node.isEditable
                val scrollable = node.isScrollable
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val meaningful = text.isNotEmpty() || desc.isNotEmpty() || id.isNotEmpty() || clickable || editable || scrollable
                if (meaningful && rect.width() > 0 && rect.height() > 0) {
                    count++
                    val indent = "  ".repeat(depth.coerceAtMost(8))
                    sb.append(indent).append("[$cls]")
                    if (id.isNotEmpty()) sb.append(" id=").append(id)
                    if (text.isNotEmpty()) sb.append(" text=\"").append(text.take(80)).append("\"")
                    if (desc.isNotEmpty()) sb.append(" desc=\"").append(desc.take(80)).append("\"")
                    val flags = buildList {
                        if (clickable) add("click")
                        if (editable) add("edit")
                        if (scrollable) add("scroll")
                    }
                    if (flags.isNotEmpty()) sb.append(" (").append(flags.joinToString(",")).append(")")
                    sb.append(" bounds=[${rect.left},${rect.top},${rect.right},${rect.bottom}] center=(${rect.centerX()},${rect.centerY()})")
                    sb.appendLine()
                }
                for (i in 0 until node.childCount) {
                    if (count >= maxNodes) break
                    walk(node.getChild(i), depth + 1)
                }
            }
            walk(root, 0)
            if (count >= maxNodes) sb.appendLine("... (truncated at $maxNodes nodes)")
            return sb.toString()
        }
        // Fallback: root uiautomator dump if Accessibility is not running
        if (isRooted()) {
            val res = runShell("uiautomator dump /data/local/tmp/autojs6x_ui.xml >/dev/null 2>&1 && cat /data/local/tmp/autojs6x_ui.xml", useRoot = true, timeoutSec = 10)
            if (res.exitCode == 0 && res.stdout.isNotBlank()) {
                return res.stdout.take(14000)
            }
        }
        return "ERROR: Accessibility Service is not running and root uiautomator dump failed."
    }

    fun runShell(command: String, useRoot: Boolean = true, timeoutSec: Int = 20): ShellResult {
        return runCatching {
            val cmd = if (useRoot) arrayOf("su", "-c", command) else arrayOf("sh", "-c", command)
            val proc = ProcessBuilder(*cmd).start()
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            val tOut = Thread {
                BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null && outBuf.length < 24000) {
                        outBuf.appendLine(line)
                    }
                }
            }
            val tErr = Thread {
                BufferedReader(InputStreamReader(proc.errorStream)).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null && errBuf.length < 12000) {
                        errBuf.appendLine(line)
                    }
                }
            }
            tOut.start()
            tErr.start()
            val finished = proc.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return ShellResult(-1, outBuf.toString().trim(), "Command timed out after ${timeoutSec}s\n" + errBuf.toString().trim())
            }
            tOut.join(1500)
            tErr.join(1500)
            ShellResult(proc.exitValue(), outBuf.toString().trim(), errBuf.toString().trim())
        }.getOrElse { e ->
            ShellResult(-1, "", e.message ?: e.toString())
        }
    }
}
