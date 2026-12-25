package dev.ide.android.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A user's shrunk release build the way the IDE does it out of the box: with R8 in its own process, from the separate
 * dex asset. [ReleaseBuildTest] forces the other mode, which needs a `Files.readString` that Android 14 to 16 lack.
 */
@RunWith(AndroidJUnit4::class)
class ReleaseBuildForkedTest : E2eTest() {

    override fun seed() = DEFAULT_SEED + mapOf("settings.buildRuntime.r8Mode" to "forked")

    @Test
    fun minifiedReleaseBundleBuildsWithForkedR8() {
        val name = uniqueName("Fork")
        createProject("Android App", name)

        val toml = "${projectDir(name)}/app/module.toml"
        val text = readDeviceFile(toml)
        shell("am force-stop $APP")
        val release = text.indexOf("\"release\"").takeIf { it >= 0 } ?: error("no release build type in $toml:\n$text")
        val flag = text.indexOf("minifyEnabled = false", release).takeIf { it >= 0 }
            ?: error("release has no minifyEnabled = false in $toml:\n$text")
        writeDeviceFile(toml, text.replaceRange(flag, flag + "minifyEnabled = false".length, "minifyEnabled = true"))
        restartAndOpen(name)

        run("bundleRelease (.aab) · app")
        awaitBuildSucceeded()
        val mapping = shell("find ${projectDir(name)}/app/build -name mapping.txt")
        if ("mapping.txt" !in mapping) failWithScreen("the release build succeeded but R8 never ran (no mapping.txt)")
    }
}
