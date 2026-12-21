package app.share2stik.update

/**
 * Pure parts of the in-app updater: version parsing and comparison, and picking the APK for this
 * device. No Android imports, so it is unit-tested on the JVM (PureLogicTest).
 */

/** `1.2.3` or `1.2.3+45`, with an optional leading `v` as in git tags. */
data class AppVersion(val major: Int, val minor: Int, val patch: Int, val build: Int? = null) : Comparable<AppVersion> {

    /** Compares major.minor.patch, then build numbers only when both sides have one. */
    override fun compareTo(other: AppVersion): Int {
        compareValues(major, other.major).let { if (it != 0) return it }
        compareValues(minor, other.minor).let { if (it != 0) return it }
        compareValues(patch, other.patch).let { if (it != 0) return it }
        if (build != null && other.build != null) return build.compareTo(other.build)
        return 0
    }

    fun isNewerThan(other: AppVersion) = this > other

    override fun toString() = "$major.$minor.$patch" + (build?.let { "+$it" } ?: "")

    companion object {
        private val RE = Regex("""^[vV]?(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:\+(\d+))?$""")

        /** Null when [text] isn't a plain version (`nightly`, `1.2.3-beta`). */
        fun parse(text: String): AppVersion? {
            val m = RE.matchEntire(text.trim()) ?: return null
            fun g(i: Int) = m.groupValues[i].takeIf { it.isNotEmpty() }?.toIntOrNull()
            return AppVersion(g(1) ?: return null, g(2) ?: 0, g(3) ?: 0, g(4))
        }

        /** The running app: versionName plus versionCode as the build number. */
        fun installed(versionName: String, versionCode: Long): AppVersion? =
            parse(versionName)?.copy(build = versionCode.toInt())
    }
}

data class ReleaseAsset(val name: String, val url: String, val size: Long, val contentType: String) {
    val isApk get() = name.lowercase().endsWith(".apk") || contentType == "application/vnd.android.package-archive"
}

data class ReleaseInfo(
    val tag: String,
    val name: String,
    val notes: String,
    val htmlUrl: String,
    val draft: Boolean,
    val prerelease: Boolean,
    val assets: List<ReleaseAsset>,
) {
    val version get() = AppVersion.parse(tag)
}

data class UpdateOffer(val release: ReleaseInfo, val version: AppVersion, val apk: ReleaseAsset)

object UpdateLogic {
    // Longer names first: "x86" is inside "x86_64".
    private val KNOWN_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

    private fun abiOf(a: ReleaseAsset): String? {
        val n = a.name.lowercase()
        return KNOWN_ABIS.firstOrNull { n.contains(it) }
    }

    /**
     * The APK for a device supporting [deviceAbis] (most preferred first, as Build.SUPPORTED_ABIS):
     * one named for the first ABI that has one, else one with no ABI in its name. Our release
     * script names the arm64 build `share2stik-<v>.apk` (no ABI), which is the fallback match.
     */
    fun pickApk(assets: List<ReleaseAsset>, deviceAbis: List<String>): ReleaseAsset? {
        val apks = assets.filter { it.isApk && it.url.isNotEmpty() }
        for (abi in deviceAbis) apks.firstOrNull { abiOf(it) == abi }?.let { return it }
        return apks.firstOrNull { abiOf(it) == null }
    }

    /** Null for drafts, prereleases, unparseable tags, versions not newer, or no APK for us. */
    fun offerFor(release: ReleaseInfo, current: AppVersion, deviceAbis: List<String>): UpdateOffer? {
        if (release.draft || release.prerelease) return null
        val v = release.version ?: return null
        if (!v.isNewerThan(current)) return null
        val apk = pickApk(release.assets, deviceAbis) ?: return null
        return UpdateOffer(release, v, apk)
    }

    /** `owner/name`, nothing else (guards against a mistyped gradle property). */
    fun validRepo(repo: String) = Regex("""^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$""").matches(repo)
}
