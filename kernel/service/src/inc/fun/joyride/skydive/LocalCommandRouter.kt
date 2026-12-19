package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.media.AudioManager

/**
 * Handles deterministic local commands (app launching, Back, Home, Recents, Volume)
 * with 0% Gemini API quota usage.
 */
internal object LocalCommandRouter {

    fun openApp(context: Context, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return false
        val pm = context.packageManager

        // Direct package name match first
        pm.getLaunchIntentForPackage(q)?.let { intent ->
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return true
        }

        // Fuzzy match against installed launcher apps
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0)
        val qLower = q.lowercase()
        val match = apps.firstOrNull {
            it.loadLabel(pm).toString().equals(q, ignoreCase = true)
        } ?: apps.firstOrNull {
            it.loadLabel(pm).toString().lowercase().contains(qLower)
        } ?: apps.firstOrNull {
            it.activityInfo.packageName.lowercase().contains(qLower)
        } ?: return false

        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        return true
    }

    fun navigate(ax: AccessibilityService, action: String): Boolean {
        return when (action.trim().uppercase()) {
            "BACK" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            "HOME" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            "RECENTS", "OVERVIEW" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            else -> false
        }
    }

    fun adjustVolume(context: Context, direction: Int): Boolean {
        val am = context.getSystemService(AudioManager::class.java) ?: return false
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        return true
    }
}
