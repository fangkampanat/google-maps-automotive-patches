package app.morphe.patches.mapsautomotive

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.iface.Method

// Tunnel arrow: no grey arrow, no "Searching for GPS..." and no "GPS signal lost" while the car's speed
// reaches Maps (WheelSpeed, patch "BYD motion sensors"). Maps decides all three from one location-state event (nzc in 26.10.120003.E:
// a good fix within 1 min, none for 10 s, a third flag). At the start of its constructor the two flags
// are passed through TunnelArrow, which reports "good fix" while a car speed went to Maps within 2 s.
// The constructor is found by structure: (boolean, boolean, boolean) in a class with two static
// Duration fields and exactly three boolean instance fields.

private const val TUNNEL_ARROW = "Lapp/morphe/extension/mapsautomotive/patches/TunnelArrow;"

@Suppress("unused")
val tunnelArrowPatch = bytecodePatch(
    name = "Tunnel arrow",
    description = "Keeps the car arrow normal (not grey, no \"Searching for GPS\") in tunnels while the car's speed reaches " +
        "Maps (BYD motion sensors).",
    default = true,
) {
    compatibleWith(compatibility)
    dependsOn(automotiveMicroGPatch)

    execute {
        requireExtensionMethod(TUNNEL_ARROW, "recentFix", listOf("Z", "Z"), "Z")
        requireExtensionMethod(TUNNEL_ARROW, "noFix10s", listOf("Z"), "Z")
        val constructor = locationStateEventConstructor()
        mutableMethodOf(constructor).addInstructions(
            0,
            """
                invoke-static/range { p1 .. p2 }, $TUNNEL_ARROW->recentFix(ZZ)Z
                move-result p1
                invoke-static/range { p2 .. p2 }, $TUNNEL_ARROW->noFix10s(Z)Z
                move-result p2
            """,
        )
    }
}

private fun BytecodePatchContext.locationStateEventConstructor(): Method {
    val found = mutableListOf<Method>()
    classDefForEach { classDef ->
        if (classDef.type.startsWith("Lapp/morphe/")) return@classDefForEach
        val durations = classDef.staticFields.count { it.type == "Lj\$/time/Duration;" || it.type == "Ljava/time/Duration;" }
        if (durations != 2) return@classDefForEach
        if (classDef.instanceFields.count() != 3 || classDef.instanceFields.any { it.type != "Z" }) return@classDefForEach
        classDef.methods.filter { it.name == "<init>" && it.parameterTypes.map { p -> p.toString() } == listOf("Z", "Z", "Z") }
            .forEach { found += it }
    }
    return found.singleOrNull() ?: throw PatchException("Expected one location-state event constructor, found ${found.joinToString { it.definingClass }}")
}
