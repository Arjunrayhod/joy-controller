package inc.`fun`.joyride.skydive

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Serializes the active Android Accessibility UI tree into a compact, token-efficient
 * summary with exact bounding-box coordinates for hybrid Vision + UI Tree tapping.
 */
internal object UiTreeSerializer {

    data class NodeMatch(val centerX: Int, val centerY: Int, val label: String, val resourceId: String)

    fun serialize(root: AccessibilityNodeInfo?, maxNodes: Int = 90): String {
        if (root == null) return "(no active window tree)"
        val sb = StringBuilder()
        val pkg = root.packageName?.toString().orEmpty()
        if (pkg.isNotEmpty()) sb.appendLine("package=$pkg")

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var count = 0
        val rect = Rect()

        while (queue.isNotEmpty() && count < maxNodes) {
            val node = queue.removeFirst()
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
            if (!node.isVisibleToUser) continue

            val text = node.text?.toString()?.trim()?.replace("\n", " ")?.take(60).orEmpty()
            val desc = node.contentDescription?.toString()?.trim()?.replace("\n", " ")?.take(60).orEmpty()
            val rawId = node.viewIdResourceName?.substringAfterLast('/').orEmpty()
            val interactive = node.isClickable || node.isEditable || node.isCheckable || node.isScrollable

            if (text.isEmpty() && desc.isEmpty() && !interactive) continue

            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) continue

            val cls = node.className?.toString()?.substringAfterLast('.') ?: "View"
            sb.append("[$count] $cls")
            if (text.isNotEmpty()) sb.append(" \"$text\"")
            if (desc.isNotEmpty() && desc != text) sb.append(" desc=\"$desc\"")
            if (rawId.isNotEmpty()) sb.append(" id=$rawId")
            sb.append(" bounds=[${rect.left},${rect.top},${rect.right},${rect.bottom}]")
            sb.append(" center=(${rect.centerX()},${rect.centerY()})")
            if (node.isClickable) sb.append(" clickable")
            if (node.isEditable) sb.append(" editable")
            if (node.isScrollable) sb.append(" scrollable")
            if (node.isCheckable) sb.append(if (node.isChecked) " checked" else " unchecked")
            if (node.isFocused) sb.append(" focused")
            sb.appendLine()
            count++
        }
        return sb.toString().trimEnd()
    }

    /**
     * Finds the best matching visible UI element by text, contentDescription, or resourceId.
     * Prioritizes exact matches and clickable/editable nodes.
     */
    fun findElement(root: AccessibilityNodeInfo?, query: String): NodeMatch? {
        if (root == null || query.isBlank()) return null
        val q = query.trim()
        val qLower = q.lowercase()

        var bestScore = 0
        var bestMatch: NodeMatch? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val rect = Rect()
        var visited = 0

        while (queue.isNotEmpty() && visited < 400) {
            val node = queue.removeFirst()
            visited++
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
            if (!node.isVisibleToUser) continue

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val fullId = node.viewIdResourceName.orEmpty()
            val shortId = fullId.substringAfterLast('/')

            var score = when {
                shortId.equals(q, ignoreCase = true) || fullId.equals(q, ignoreCase = true) -> 100
                text.equals(q, ignoreCase = true) || desc.equals(q, ignoreCase = true) -> 95
                text.lowercase().contains(qLower) || desc.lowercase().contains(qLower) -> 70
                shortId.lowercase().contains(qLower) -> 60
                else -> 0
            }
            if (score == 0) continue

            if (node.isClickable || node.isEditable) score += 20
            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) continue

            if (score > bestScore) {
                bestScore = score
                bestMatch = NodeMatch(
                    centerX = rect.centerX(),
                    centerY = rect.centerY(),
                    label = text.ifEmpty { desc.ifEmpty { shortId } },
                    resourceId = shortId
                )
            }
        }
        return bestMatch
    }

    /** Returns a lightweight hash of the current window + top elements to detect UI state changes. */
    fun uiSignature(root: AccessibilityNodeInfo?): Int {
        if (root == null) return 0
        var hash = root.packageName?.toString()?.hashCode() ?: 0
        val count = minOf(root.childCount, 12)
        for (i in 0 until count) {
            val child = root.getChild(i) ?: continue
            hash = 31 * hash + (child.text?.toString()?.hashCode() ?: 0)
            hash = 31 * hash + (child.viewIdResourceName?.hashCode() ?: 0)
        }
        return hash
    }
}
