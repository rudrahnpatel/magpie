package app.share2stik

import app.share2stik.update.AppVersion
import app.share2stik.update.ReleaseAsset
import app.share2stik.update.ReleaseInfo
import app.share2stik.update.UpdateLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateLogicTest {
    private fun apk(name: String) = ReleaseAsset(name, "https://x/$name", 1, "application/octet-stream")
    private fun release(tag: String, vararg assets: ReleaseAsset, draft: Boolean = false, pre: Boolean = false) =
        ReleaseInfo(tag, tag, "notes", "", draft, pre, assets.toList())

    @Test
    fun parsesTags() {
        assertEquals(AppVersion(1, 2, 3), AppVersion.parse("v1.2.3"))
        assertEquals(AppVersion(1, 2, 3, 45), AppVersion.parse("1.2.3+45"))
        assertEquals(AppVersion(2, 0, 0), AppVersion.parse("V2"))
        assertNull(AppVersion.parse("1.2.3-beta"))
        assertNull(AppVersion.parse("nightly"))
        assertEquals(AppVersion(0, 1, 0, 7), AppVersion.installed("0.1.0", 7))
    }

    @Test
    fun comparesNameThenBuild() {
        val installed = AppVersion.installed("1.2.3", 5)!!
        assertTrue(AppVersion.parse("v1.2.4")!!.isNewerThan(installed))
        assertTrue(AppVersion.parse("v1.10.0")!!.isNewerThan(installed))
        assertFalse(AppVersion.parse("v1.2.3")!!.isNewerThan(installed)) // no build: same version
        assertTrue(AppVersion.parse("v1.2.3+6")!!.isNewerThan(installed))
        assertFalse(AppVersion.parse("v1.2.3+5")!!.isNewerThan(installed))
        assertFalse(AppVersion.parse("v1.1.9+99")!!.isNewerThan(installed))
    }

    @Test
    fun picksApkForAbi() {
        val assets = listOf(apk("share2stik-1.0.0-x86_64.apk"), apk("share2stik-1.0.0-arm64-v8a.apk"), apk("notes.txt"))
        assertEquals("share2stik-1.0.0-arm64-v8a.apk", UpdateLogic.pickApk(assets, listOf("arm64-v8a", "armeabi-v7a"))?.name)
        assertEquals("share2stik-1.0.0-x86_64.apk", UpdateLogic.pickApk(assets, listOf("x86_64", "x86"))?.name)
        assertNull(UpdateLogic.pickApk(assets, listOf("x86")))
        // Our release script names the arm64 build without an ABI: the fallback.
        assertEquals("share2stik-1.0.0.apk", UpdateLogic.pickApk(listOf(apk("share2stik-1.0.0.apk")), listOf("arm64-v8a"))?.name)
    }

    @Test
    fun offersOnlyNewerFinalReleases() {
        val cur = AppVersion.installed("0.1.0", 1)!!
        val abis = listOf("arm64-v8a")
        assertNotNull(UpdateLogic.offerFor(release("v0.2.0", apk("share2stik-0.2.0.apk")), cur, abis))
        assertNull(UpdateLogic.offerFor(release("v0.2.0", apk("share2stik-0.2.0.apk"), draft = true), cur, abis))
        assertNull(UpdateLogic.offerFor(release("v0.2.0", apk("share2stik-0.2.0.apk"), pre = true), cur, abis))
        assertNull(UpdateLogic.offerFor(release("v0.1.0", apk("share2stik-0.1.0.apk")), cur, abis))
        assertNull(UpdateLogic.offerFor(release("v0.2.0"), cur, abis))
    }

    @Test
    fun repoSetting() {
        assertTrue(UpdateLogic.validRepo("someone/share2stik"))
        assertFalse(UpdateLogic.validRepo(""))
        assertFalse(UpdateLogic.validRepo("https://github.com/a/b"))
    }
}
