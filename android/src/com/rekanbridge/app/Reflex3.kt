package com.rekanbridge.app

/**
 * v3 reflex (PROTOCOL-V3.md §6.1) on top of the v2 reflex: dialog
 * fingerprint classification.
 *
 * - Permission controller / packageinstaller package -> Permission:
 *   never closed automatically; the program/batch pauses for the user.
 * - "Open with" chooser (android package, or a label containing
 *   "Buka dengan"/"Open with" — detection strings) -> Chooser:
 *   never picks automatically.
 * - Generic informative dialog: exactly one safe close button
 *   (v2 list + "Oke"/"Baik"/"Okay") and no sensitive word -> Close.
 * - Dialog with a transaction sensitive word -> never touched.
 */
object Reflex3 {

    sealed class Decision {
        object None : Decision()
        data class Close(val nodeIndex: Int, val buttonText: String) : Decision()
        data class Permission(val packageName: String) : Decision()
        object Chooser : Decision()
    }

    // Detection labels matched against other apps' popup buttons:
    // Indonesian entries kept, English equivalents added.
    private val SAFE_CLOSE_LABELS = setOf(
        "lewati", "skip", "nanti saja", "lain kali",
        "saya mengerti", "mengerti", "tutup", "oke", "baik", "ok",
        "not now", "later", "maybe later", "no thanks",
        "i understand", "got it", "close", "dismiss", "okay"
    )

    fun isChooser(nodes: List<NodeData>, fgPackage: String): Boolean {
        if (fgPackage == "android") return true
        return nodes.any { n ->
            val label = n.label
            label.contains("Buka dengan", ignoreCase = true) ||
                label.contains("Open with", ignoreCase = true)
        }
    }

    private fun hasSensitiveText(nodes: List<NodeData>): Boolean =
        nodes.any { n ->
            Guard.sensitiveKeyword(n.text) != null || Guard.sensitiveKeyword(n.desc) != null
        }

    fun classify(nodes: List<NodeData>, fgPackage: String): Decision {
        if (Reflex.isPermissionPackage(fgPackage)) {
            return Decision.Permission(fgPackage)
        }
        if (isChooser(nodes, fgPackage)) return Decision.Chooser
        if (hasSensitiveText(nodes)) return Decision.None

        // Safe close button: exactly one candidate, so we never guess.
        val candidates = ArrayList<Int>()
        for (i in nodes.indices) {
            val n = nodes[i]
            if (!n.clickable || !n.enabled) continue
            val label = n.label.trim().lowercase()
            if (label in SAFE_CLOSE_LABELS) candidates.add(i)
        }
        if (candidates.size == 1) {
            val idx = candidates[0]
            val label = nodes[idx].label.trim()
            // "OK" still needs informative text (v2 rule).
            if (label.equals("OK", ignoreCase = true) && !Reflex.hasInformativeText(nodes)) {
                return Decision.None
            }
            return Decision.Close(idx, label)
        }
        if (candidates.size > 1) {
            // More than one safe button: hand over to the v2 reflex
            // (first direct pattern) only when every candidate is a
            // pure v2 pattern.
            val v2 = Reflex.decide(nodes, fgPackage)
            if (v2 is Reflex.Decision.Close) return Decision.Close(v2.nodeIndex, v2.buttonText)
        }
        return Decision.None
    }
}
