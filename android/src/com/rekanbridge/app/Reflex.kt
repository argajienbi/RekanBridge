package com.rekanbridge.app

/**
 * Known-popup reflex (PROTOCOL-V2 §4), pure JVM over [NodeData]:
 * test/ReflexTest.kt.
 *
 * Initial patterns: a clickable button whose exact text (case-insensitive)
 * is one of the multilingual close labels below (Indonesian labels such as
 * "Lewati"/"Nanti saja" are detection strings matched against other apps'
 * popups, kept alongside their English equivalents — not UI text).
 * "OK" only when the dialog also carries informative text and is not a
 * transaction confirmation (informative text containing a v1 sensitive word).
 * Android permission dialogs (permission controller package) are NEVER
 * closed automatically: they are returned as [Decision.Permission] so they
 * can be audit-logged and handed to the user.
 */
object Reflex {

    sealed class Decision {
        object None : Decision()
        data class Close(val nodeIndex: Int, val buttonText: String) : Decision()
        data class Permission(val packageName: String) : Decision()
    }

    // Detection labels matched against other apps' popup buttons:
    // Indonesian entries kept, English equivalents added.
    private val CLOSE_LABELS = setOf(
        "lewati", "skip", "nanti saja", "lain kali",
        "saya mengerti", "mengerti", "tutup",
        "not now", "later", "maybe later", "no thanks",
        "i understand", "got it", "close", "dismiss"
    )

    fun isPermissionPackage(pkg: String): Boolean {
        val p = pkg.lowercase()
        return p.contains("permissioncontroller") ||
            p == "com.android.packageinstaller" ||
            p.contains("packageinstaller")
    }

    fun decide(nodes: List<NodeData>, fgPackage: String): Decision {
        if (isPermissionPackage(fgPackage)) {
            return Decision.Permission(fgPackage)
        }
        // Direct-pattern button.
        for (i in nodes.indices) {
            val n = nodes[i]
            if (!n.clickable || !n.enabled) continue
            val label = n.label.trim()
            if (label.isEmpty()) continue
            if (label.lowercase() in CLOSE_LABELS) {
                return Decision.Close(i, label)
            }
        }
        // "OK" only with non-transaction informative text in the same dialog.
        val okIndex = nodes.indexOfFirst { n ->
            n.clickable && n.enabled && n.label.trim().equals("OK", ignoreCase = true)
        }
        if (okIndex >= 0 && hasInformativeText(nodes)) {
            return Decision.Close(okIndex, nodes[okIndex].label.trim())
        }
        return Decision.None
    }

    /**
     * Informative text: a node with >= 15 characters of text that is not
     * the OK button itself and contains no transaction sensitive word
     * (the v1 list in Guard).
     */
    internal fun hasInformativeText(nodes: List<NodeData>): Boolean {
        for (n in nodes) {
            val text = n.text.trim()
            if (text.length < 15) continue
            if (Guard.sensitiveKeyword(text) != null) return false
            return true
        }
        return false
    }
}
