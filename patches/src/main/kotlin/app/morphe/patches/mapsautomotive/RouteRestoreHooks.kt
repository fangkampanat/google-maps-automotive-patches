package app.morphe.patches.mapsautomotive

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import java.util.logging.Logger

// Maps takes up the last trip as it starts. Part of the core patch. In 26.11.300005.E one class (iwk, "CarNavRestoreLoader")
// does it: e(outcome) takes every end, an enum with readable names, and g(int) counts the steps; both go to the problem
// report. Before that Maps turns a guest away, whom it knows by a ban on changing accounts (ius.h). BYD's Android 11 has that
// ban for the car's only user, so its driver never got a trip back: here alone RouteRestore.isGuest decides. Maps' other
// questions for a guest stay. Required: anything else than one of each fails the patch.

private const val ROUTE_RESTORE_CLASS = "Lapp/morphe/extension/mapsautomotive/patches/RouteRestore;"
private const val OUTCOME_TRACE = "Nav restore attempt outcome was: %s\n"
private const val KNOWN_OUTCOME = "SUCCESS_FROM_CACHED_DIRECTIONS"
private const val GUEST_OUTCOME = "SHOULD_NOT_NAV_RESTORE_GUEST_MODE"
private const val ACCOUNTS_BAN = "no_modify_accounts"
private const val HAS_BAN = "Landroid/os/UserManager;->hasUserRestriction(Ljava/lang/String;)Z"
private val routeRestoreLogger = Logger.getLogger("app.morphe.patches.mapsautomotive.RouteRestoreHooks")

private fun Method.holdsText(text: String) = implementation?.instructions?.any { stringReferenceOf(it)?.string == text } == true

internal fun BytecodePatchContext.recordRouteRestore() {
    requireExtensionMethod(ROUTE_RESTORE_CLASS, "outcome", listOf("Ljava/lang/Object;"), "V")
    requireExtensionMethod(ROUTE_RESTORE_CLASS, "step", listOf("I"), "V")
    requireExtensionMethod(ROUTE_RESTORE_CLASS, "isGuest", listOf("Landroid/content/Context;"), "Z")
    val loaders = mutableListOf<Pair<ClassDef, Method>>()
    classDefForEach { classDef ->
        if (classDef.type.startsWith("Lapp/morphe/")) return@classDefForEach
        classDef.methods.filter { it.holdsText(OUTCOME_TRACE) }.forEach { loaders += classDef to it }
    }
    val (loader, outcome) = loaders.singleOrNull()
        ?: throw PatchException("Expected one end of Maps' route restore, found ${loaders.joinToString { "${it.second}" }}")
    val names = outcome.parameterTypes.singleOrNull()?.toString()?.let { classDefByOrNull(it) }
    if (AccessFlags.STATIC.isSet(outcome.accessFlags) || outcome.returnType != "V" || names?.superclass != "Ljava/lang/Enum;" ||
        names.methods.none { it.name == "<clinit>" && it.holdsText(KNOWN_OUTCOME) }
    ) {
        throw PatchException("$outcome does not take the outcome of the route restore")
    }
    val steps = loader.methods.filter {
        !AccessFlags.STATIC.isSet(it.accessFlags) && it.returnType == "V" && it.parameterTypes.map { type -> type.toString() } == listOf("I")
    }
    val step = steps.singleOrNull() ?: throw PatchException("Expected one step counter in ${loader.type}, found ${steps.joinToString()}")
    mutableMethodOf(outcome).addInstruction(0, "invoke-static/range { p1 .. p1 }, $ROUTE_RESTORE_CLASS->outcome(Ljava/lang/Object;)V")
    mutableMethodOf(step).addInstruction(0, "invoke-static/range { p1 .. p1 }, $ROUTE_RESTORE_CLASS->step(I)V")
    routeRestoreLogger.info("Route restore: ends in $outcome, steps in $step")
    asksWhetherGuest(names, outcome)
}

// The question for a guest right before the outcome that turns one away: call, move-result, if-eqz, sget-object, outcome.
private fun BytecodePatchContext.asksWhetherGuest(names: ClassDef, outcome: Method) {
    val named = names.methods.single { it.name == "<clinit>" }.implementation!!.instructions.toList()
    val text = named.indexOfFirst { stringReferenceOf(it)?.string == GUEST_OUTCOME }
    val guest = named.drop(text + 1).firstOrNull { it.opcode == Opcode.SPUT_OBJECT }?.takeIf { text >= 0 }?.let(::memberKey)
        ?: throw PatchException("${names.type} has no $GUEST_OUTCOME")
    val askers = mutableListOf<Method>()
    val users = mutableListOf<Method>()
    classDefForEach { classDef ->
        if (classDef.type.startsWith("Lapp/morphe/")) return@classDefForEach
        classDef.methods.forEach { method ->
            val code = method.implementation?.instructions ?: return@forEach
            if (code.any { it.opcode == Opcode.SGET_OBJECT && memberKey(it) == guest }) users += method
            if (AccessFlags.STATIC.isSet(method.accessFlags) && method.returnType == "Z" &&
                method.parameterTypes.map { it.toString() } == listOf("Landroid/content/Context;") &&
                method.holdsText(ACCOUNTS_BAN) && code.any { memberKey(it) == HAS_BAN }
            ) {
                askers += method
            }
        }
    }
    val asker = askers.singleOrNull() ?: throw PatchException("Expected one question for a guest, found ${askers.joinToString()}")
    val user = users.singleOrNull() ?: throw PatchException("Expected one use of $guest, found ${users.joinToString()}")
    val method = mutableMethodOf(user)
    val code = method.implementation!!.instructions.toList()
    val at = code.indices.filter { code[it].opcode == Opcode.SGET_OBJECT && memberKey(code[it]) == guest }.singleOrNull() ?: -1
    val call = code.getOrNull(at - 3)
    val answer = (code.getOrNull(at - 2) as? OneRegisterInstruction)?.registerA
    if (call !is FiveRegisterInstruction || call.opcode != Opcode.INVOKE_STATIC ||
        memberKey(call) != "${asker.definingClass}->${asker.name}(Landroid/content/Context;)Z" ||
        code[at - 2].opcode != Opcode.MOVE_RESULT || code[at - 1].opcode != Opcode.IF_EQZ ||
        (code[at - 1] as OneRegisterInstruction).registerA != answer ||
        code.getOrNull(at + 1)?.let(::memberKey) != "${outcome.definingClass}->${outcome.name}(${names.type})V"
    ) {
        throw PatchException("$user does not turn a guest away as expected")
    }
    method.replaceInstruction(at - 3, "invoke-static { v${call.registerC} }, $ROUTE_RESTORE_CLASS->isGuest(Landroid/content/Context;)Z")
    routeRestoreLogger.info("Route restore: asks whether the driver is a guest in $user, was $asker")
}
