package app.morphe.patches.mapsautomotive

import app.morphe.patcher.patch.PatchException
import java.util.logging.Logger

private const val INPUT_MIN_SDK_26_10 = "30"
private const val INPUT_MIN_SDK_26_11 = "32"
private const val INPUT_VERSION_CODE_26_11 = "1068917791"
private val mapsBuildLogger = Logger.getLogger("app.morphe.patches.mapsautomotive.MapsBuild")

// The builds of Google Maps for Android Automotive that these patches change, told apart by the APK's
// minSdk. The manifest patch, which every other patch here runs after, selects the build of its job:
// Morphe Desktop can patch several APKs in one session.
internal enum class MapsBuild(
    private val versionName: String,
    val minSdk: String,
    // The only accepted version code. Null: the hooks decide whether another build with this minSdk works.
    private val versionCode: String?,
    // The patched app's package name.
    val packageName: String,
) {
    // For Android 11. R8 moved the calls of most newer APIs into outline methods.
    MAPS_26_10("26.10.120003.E", INPUT_MIN_SDK_26_10, null, PATCHED_PACKAGE_NAME),

    // For Android 12L. R8 dropped the SDK checks up to API 32 and the outlines with them, so Maps' own code
    // calls API 30 to 32 directly. The app keeps Google's package name. Only the core patch supports it yet.
    MAPS_26_11("26.11.300005.E", INPUT_MIN_SDK_26_11, INPUT_VERSION_CODE_26_11, ORIGINAL_PACKAGE_NAME),
    ;

    // Whether only this one APK is accepted, so that a hook which finds nothing to change is an error.
    val isExact get() = versionCode != null

    companion object {
        private var selected: MapsBuild? = null

        val current get() = selected ?: throw PatchException("The manifest patch has not selected the Maps build")

        fun select(minSdk: String, versionCode: String): MapsBuild {
            selected = null
            val build = entries.singleOrNull { it.minSdk == minSdk } ?: throw PatchException(
                "Expected Google Maps for Android Automotive with minSdk ${entries.joinToString(" or ") { it.minSdk }}, " +
                    "found '$minSdk'",
            )
            if (build.versionCode != null && build.versionCode != versionCode) {
                throw PatchException(
                    "Expected Google Maps ${build.versionName} (version code ${build.versionCode}), found version code '$versionCode'",
                )
            }
            selected = build
            mapsBuildLogger.info("Google Maps ${build.versionName}: the app's package name is ${build.packageName}")
            return build
        }
    }
}

// First line of each separate patch's blocks: whether they leave this Maps build alone, because the patch
// has not been moved to it. The block that names the patch logs it.
internal fun notOnThisMapsBuild(name: String? = null): Boolean {
    if (MapsBuild.current == MapsBuild.MAPS_26_10) return false
    if (name != null) mapsBuildLogger.info("$name: not available on this Google Maps build yet, left out")
    return true
}
