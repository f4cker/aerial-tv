package app.orchard.tv.update

/**
 * Where this build's updates come from: the fork's GitHub releases, and nothing else. Each release
 * carries `version.txt` (its version, e.g. "2.21-flick.1"), `notes.json` (ReleaseNotes) and one APK
 * per flavor, `aerial-standard.apk` and `aerial-guard.apk`. `releases/latest/download/<name>` always
 * answers with the latest release's file. Not the upstream website or releases: they carry the
 * upstream's builds, signed with another key.
 */
object ReleaseSource {
    const val REPO = "f4cker/aerial-tv"

    /** The latest release's page, for a phone (Control Center's QR code). */
    const val PAGE = "https://github.com/$REPO/releases/latest"

    private const val DOWNLOAD = "https://github.com/$REPO/releases/latest/download/"
    const val VERSION_URL = DOWNLOAD + "version.txt"
    const val NOTES_URL = DOWNLOAD + "notes.json"

    /**
     * The latest release as GitHub's API describes it, for its tag ([versionFromApi]) when
     * [VERSION_URL] cannot be read: release files are served from another host
     * (release-assets.githubusercontent.com), which some networks cannot reach although they
     * reach github.com.
     */
    const val LATEST_API = "https://api.github.com/repos/$REPO/releases/latest"

    /** The version a [LATEST_API] answer names ("v2.21-flick.3" → "2.21-flick.3"), or null. */
    fun versionFromApi(json: String): String? =
        runCatching { org.json.JSONObject(json).optString("tag_name") }.getOrNull()
            ?.trim()?.removePrefix("v")?.takeIf { it.isNotEmpty() && AerialVersion.valid(it) }

    /** The release file for [flavor] ("standard", "guard"). */
    fun apkName(flavor: String) = "aerial-$flavor.apk"

    /** Where the APK for [flavor] is downloaded from, in the order tried. */
    fun apkUrls(flavor: String): List<String> = listOf(DOWNLOAD + apkName(flavor))

    /**
     * A page that walks a computer through setting up this TV (the upstream site's, which installs
     * the upstream build): none for the fork, so Control Center's setup page shows no QR code.
     */
    val SETUP_PAGE: String? = null
}

/**
 * Versions as the fork names them: the upstream's dotted numbers, then the fork's own count,
 * "2.21-flick.1". Compared by the numbers first, then the count, which a version without one has
 * as 0: 2.21-flick.2 after 2.21-flick.1, 2.22-flick.1 after both, 2.21-flick.1 after 2.21.
 */
object AerialVersion {
    private val format = Regex("(\\d+(?:\\.\\d+)*)(?:-flick\\.(\\d+))?")

    /** Whether [v] is a version at all ("2.21", "2.21-flick.1"). */
    fun valid(v: String): Boolean = format.matches(v)

    /** This build's version from its versionName, the flavor's and the diagnostic build's suffix left off. */
    fun own(versionName: String): String = versionName.replace("-guard", "").replace("-diag", "")

    /** Whether [a] comes after [b]. Anything that is not a version counts as 0. */
    fun newer(a: String, b: String): Boolean {
        val (x, xf) = parts(a)
        val (y, yf) = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return xf > yf
    }

    private fun parts(v: String): Pair<List<Int>, Int> {
        val m = format.matchEntire(v.trim()) ?: return listOf(0) to 0
        return m.groupValues[1].split('.').map { it.toIntOrNull() ?: 0 } to (m.groupValues[2].toIntOrNull() ?: 0)
    }
}
