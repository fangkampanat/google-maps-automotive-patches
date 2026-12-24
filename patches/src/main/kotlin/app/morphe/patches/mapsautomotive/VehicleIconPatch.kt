package app.morphe.patches.mapsautomotive

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import java.util.logging.Logger

// Vehicle icon: Google's 3D car, SUV or truck on the map instead of the arrow. Class names are those of 26.11.300005.E.
// The displayer (hxv, "NavatarDisplayer" in Maps' dump) starts with every car map. When Google's switch is on it reads the
// icon's name, color and version from Maps' store (mjp) for the current travel mode, loads the model and puts it on the
// map. This build has no screen that fills the store, and one of the store's two forms cannot even be written.
// The patch
// - passes the one read of Google's switch through VehicleIcon.flag;
// - makes the displayer a VehicleIcon.Controller: read and write the store, start again, tell the marker on the map;
// - tells VehicleIcon when the displayer starts, before anything else in it, and when it stops;
// - lets both forms of the store take a name. The old form (mjc, single preferences) gets the method that R8 emptied.
//   The new one (mjd, one message per travel mode) writes the name only; the map asks for a version too, so the version
//   (1, or 0 without a name) and the color (0) are written with it;
// - adds the "Vehicle icon" row to Maps' Settings.
// Required: a missing anchor, an ambiguity or an unknown layout fails the patch.

private const val VEHICLE_ICON = "Lapp/morphe/extension/mapsautomotive/patches/VehicleIcon;"
private const val ICON_CONTROLLER = "Lapp/morphe/extension/mapsautomotive/patches/VehicleIcon\$Controller;"
private const val DISPLAYER_DUMP = "NavatarDisplayer:"
/** The map's marker while a model shows. */
private const val MODEL_MARKER = "NAVIGATION_CUSTOM_3D_CHEVRON"
private const val STRING = "Ljava/lang/String;"
private const val INTEGER = "Ljava/lang/Integer;"
private const val ENUM = "Ljava/lang/Enum;"
private val vehicleIconLogger = Logger.getLogger("app.morphe.patches.mapsautomotive.VehicleIconPatch")

@Suppress("unused")
val vehicleIconPatch = bytecodePatch(
    name = "Vehicle icon",
    description = "Adds a Vehicle icon row to Settings: Google's 3D car, SUV or truck on the map instead of the arrow. " +
        "The arrow stays until you choose one, and whenever Maps can't show the icon.",
    default = true,
) {
    compatibleWith(compatibility)
    dependsOn(automotiveMicroGPatch)

    execute {
        requireExtensionMethod(VEHICLE_ICON, "flag", listOf("Z"), "Z")
        requireExtensionMethod(VEHICLE_ICON, "started", listOf(ICON_CONTROLLER), "V")
        requireExtensionMethod(VEHICLE_ICON, "stopped", listOf(ICON_CONTROLLER), "V")
        requireExtensionMethod(VEHICLE_ICON, "getSettingsTitle", listOf("Landroid/content/Context;"), STRING)
        requireExtensionMethod(VEHICLE_ICON, "getSettingsSummary", listOf("Landroid/content/Context;"), STRING)
        requireExtensionMethod(
            VEHICLE_ICON, "getSettingsAction",
            listOf("Landroid/content/Context;", "Landroid/view/View;"), "Ljava/lang/Runnable;",
        )
        // Everything is found and checked before a class changes.
        val displayer = iconDisplayer()
        val store = iconStore(displayer)
        val oldForm = oldFormWriter(store)
        val newForm = newFormWrite(store)

        passFlagReads("Vehicle icon", mapOf(displayer.switch to "$VEHICLE_ICON->flag"))
        mutableClassDefBy(store.old).methods.apply {
            remove(single { it.name == store.set.name && it.takes() == store.set.takes() })
            add(oldForm)
        }
        mutableMethodOf(newForm.method).addInstructions(newForm.index, newForm.smali)
        addController(displayer, store)
        IncludedFeatures.features += "vehicle_icon"
        IncludedFeatures.settingsRows += VEHICLE_ICON
        vehicleIconLogger.info(
            "Vehicle icon: displayer ${displayer.type.type}, switch ${displayer.switch.method}, store ${store.type} " +
                "(${store.old.type}, ${store.new.type}), travel mode ${store.mode}",
        )
    }
}

private fun noIcon(message: String): Nothing = throw PatchException("Vehicle icon: $message")
private fun Method.iconCode(): List<Instruction> = implementation?.instructions?.toList() ?: emptyList()
private fun Instruction.iconText() = ((this as? ReferenceInstruction)?.reference as? StringReference)?.string
private fun Instruction.iconField() = (this as? ReferenceInstruction)?.reference as? FieldReference
private fun Instruction.iconCall() = (this as? ReferenceInstruction)?.reference as? MethodReference
private fun FieldReference.iconKey() = "$definingClass->$name:$type"
private fun MethodReference.takes() = parameterTypes.map { it.toString() }
private fun MethodReference.smali() = "$definingClass->$name(${parameterTypes.joinToString("")})$returnType"

private fun Instruction.iconRegisters(): List<Int> = when (this) {
    is FiveRegisterInstruction -> listOf(registerC, registerD, registerE, registerF, registerG).take(registerCount)
    is RegisterRangeInstruction -> (startRegister until startRegister + registerCount).toList()
    is ThreeRegisterInstruction -> listOf(registerA, registerB, registerC)
    is TwoRegisterInstruction -> listOf(registerA, registerB)
    is OneRegisterInstruction -> listOf(registerA)
    else -> emptyList()
}

private fun BytecodePatchContext.implementers(type: String): List<ClassDef> {
    val found = mutableListOf<ClassDef>()
    classDefForEach { classDef -> if (type in classDef.interfaces) found += classDef }
    return found
}

/** [current] gives the map's marker source, [marker] its marker. */
private class IconDisplayer(
    val type: ClassDef, val start: Method, val stop: Method, val switch: FlagRead, val current: MethodReference, val marker: MethodReference,
)

private fun BytecodePatchContext.iconDisplayer(): IconDisplayer {
    val dumps = mutableListOf<Method>()
    classDefForEach { classDef ->
        if (classDef.type.startsWith("Lapp/morphe/extension/")) return@classDefForEach
        classDef.methods.filterTo(dumps) { method -> method.iconCode().any { it.iconText()?.contains(DISPLAYER_DUMP) == true } }
    }
    val dump = dumps.singleOrNull() ?: noIcon("expected one dump of the $DISPLAYER_DUMP, found $dumps")
    val type = classDefBy(dump.definingClass)
    val code = dump.iconCode()
    // The dump starts with Google's switch ("isEnabled"), asked from the interface of car switches.
    val ask = code.firstOrNull { it.opcode == Opcode.INVOKE_INTERFACE }?.iconCall()
        ?.takeIf { it.returnType == "Z" && it.parameterTypes.isEmpty() } ?: noIcon("$dump does not start with a switch")
    val switches = implementers(ask.definingClass).singleOrNull() ?: noIcon("expected one ${ask.definingClass}")
    val switch = switches.methods.single { it.name == ask.name && it.returnType == "Z" && it.parameterTypes.isEmpty() }
        .let { flagReadOf(it) ?: noIcon("$it reads no switch") }

    // Then the marker: this.source().marker(), a constant of the enum of markers.
    val at = code.indexOfFirst { it.opcode == Opcode.INVOKE_VIRTUAL && it.iconCall()?.definingClass == type.type }
    val current = code.getOrNull(at)?.iconCall()?.takeIf { it.parameterTypes.isEmpty() } ?: noIcon("$dump does not ask for the marker")
    val marker = code.getOrNull(at + 2)?.takeIf { it.opcode == Opcode.INVOKE_INTERFACE }?.iconCall()
        ?.takeIf { it.definingClass == current.returnType && it.parameterTypes.isEmpty() } ?: noIcon("$dump does not read the marker")
    val markers = classDefByOrNull(marker.returnType)
    if (markers?.superclass != ENUM || markers.methods.none { it.name == "<clinit>" && it.iconCode().any { step -> step.iconText() == MODEL_MARKER } }) {
        noIcon("${marker.returnType} has no $MODEL_MARKER")
    }

    // Its interface has two methods: the one that asks the switch starts it, the other stops it.
    val own = type.interfaces.singleOrNull()?.let { classDefByOrNull(it) } ?: noIcon("${type.type} has the interfaces ${type.interfaces}")
    val both = own.methods.map { called ->
        if (called.returnType != "V" || called.parameterTypes.isNotEmpty()) noIcon("unexpected $called")
        type.methods.single { it.name == called.name && it.returnType == "V" && it.parameterTypes.isEmpty() }
    }
    val (starts, stops) = both.partition { method -> method.iconCode().any { it.iconCall()?.smali() == ask.smali() } }
    if (starts.size != 1 || stops.size != 1) noIcon("expected a start and a stop in ${own.type}, found $both")
    (starts + stops).forEach { if (0 in jumpTargets(it, it.iconCode())) noIcon("a jump leads to the start of $it") }
    return IconDisplayer(type, starts.single(), stops.single(), switch, current, marker)
}

/** Maps' store of the icon and how the displayer gets to it. [mode]: the enum of travel modes. */
private class IconStore(
    val type: String, val mode: String, val field: String, val modeSource: String, val modeField: String,
    val name: Method, val set: Method, val color: Method, val version: Method, val old: ClassDef, val new: ClassDef,
)

private fun BytecodePatchContext.iconStore(displayer: IconDisplayer): IconStore {
    val fields = displayer.type.fields.filter { !AccessFlags.STATIC.isSet(it.accessFlags) }
    // The store: an interface with one method (name, mode)V.
    val stores = fields.mapNotNull { field ->
        val type = classDefByOrNull(field.type)?.takeIf { AccessFlags.INTERFACE.isSet(it.accessFlags) } ?: return@mapNotNull null
        val set = type.methods.singleOrNull { it.returnType == "V" && it.parameterTypes.size == 2 && it.parameterTypes[0].toString() == STRING }
            ?: return@mapNotNull null
        if (classDefByOrNull(set.parameterTypes[1].toString())?.superclass != ENUM) null else Triple(field, type, set)
    }
    val (field, type, set) = stores.singleOrNull() ?: noIcon("expected one store in ${displayer.type.type}, found ${stores.map { it.first }}")
    val mode = set.parameterTypes[1].toString()
    val getters = type.methods.filter { it.takes() == listOf(mode) }
    val name = getters.singleOrNull { it.returnType == STRING } ?: noIcon("expected one name in ${type.type}")
    val numbers = getters.filter { it.returnType == "I" }
    val code = displayer.start.iconCode()

    // The displayer looks the icon up in Google's list by name and version, so that number is the version.
    val lookup = code.indices.singleOrNull {
        code[it].opcode == Opcode.INVOKE_INTERFACE && code[it].iconCall()?.returnType == INTEGER && code[it].iconCall()?.takes() == listOf(STRING, "I")
    } ?: noIcon("expected one lookup by name and version in ${displayer.start}")
    val versionRegister = (code[lookup] as FiveRegisterInstruction).registerE
    val result = (0 until lookup).last { versionRegister in code[it].iconRegisters().take(1) && code[it].opcode.setsRegister() }
    val versionCall = code[result - 1].iconCall()?.takeIf { code[result].opcode == Opcode.MOVE_RESULT }
    val version = numbers.singleOrNull { it.name == versionCall?.name && it.definingClass == versionCall.definingClass }
        ?: noIcon("the version in ${displayer.start} does not come from ${type.type}")
    val color = (numbers - version).singleOrNull() ?: noIcon("expected a color and a version in ${type.type}, found $numbers")

    // The travel mode: every call that gives one in the start is the same method of one of the displayer's fields.
    val sources = code.filter { it.opcode == Opcode.INVOKE_VIRTUAL }.mapNotNull { it.iconCall() }
        .filter { it.returnType == mode && it.parameterTypes.isEmpty() }.distinctBy { it.smali() }
    val source = sources.singleOrNull() ?: noIcon("expected one source of the travel mode in ${displayer.start}, found $sources")
    val modeField = fields.singleOrNull { it.type == source.definingClass } ?: noIcon("${displayer.type.type} has no single ${source.definingClass}")

    val forms = implementers(type.type)
    val (olds, news) = forms.partition { form -> form.writer(set).iconCode().map { it.opcode } == listOf(Opcode.CONST_4, Opcode.THROW) }
    return IconStore(
        type.type, mode, field.iconKey(), source.smali(), modeField.iconKey(), name, set, color, version,
        olds.singleOrNull() ?: noIcon("expected one store that cannot be written, found ${olds.map { it.type }}"),
        news.singleOrNull() ?: noIcon("expected one store that can be written, found ${news.map { it.type }}"),
    )
}

private fun ClassDef.writer(set: Method) = same(set)
private fun ClassDef.same(method: Method) = methods.singleOrNull {
    it.name == method.name && it.returnType == method.returnType && it.takes() == method.takes()
} ?: noIcon("$type lacks ${method.name}")

/** The preferences of the old form: [name], [color] and [version] are keys; the others are the calls that read and write them. */
private class IconPreferences(
    val field: String, val drive: String, val name: String, val color: String, val version: String, val getNumber: String, val putText: String, val putNumber: String,
)

private fun BytecodePatchContext.iconPreferences(store: IconStore): IconPreferences {
    // "preferences.get(KEY, default)" in the getter: the call and its key.
    fun read(getter: Method, value: String): Pair<MethodReference, FieldReference> {
        val code = store.old.same(getter).iconCode()
        val call = code.indices.singleOrNull { index ->
            code[index].opcode == Opcode.INVOKE_INTERFACE && code[index].iconCall()?.let { it.returnType == value && it.takes().size == 2 && it.takes()[1] == value } == true
        } ?: noIcon("expected one read in ${store.old.type}->${getter.name}")
        val reference = code[call].iconCall()!!
        val keys = code.take(call).filter { it.opcode == Opcode.SGET_OBJECT }.mapNotNull { it.iconField() }.filter { it.type == reference.takes()[0] }
        return reference to (keys.singleOrNull() ?: noIcon("expected one key in ${store.old.type}->${getter.name}, found $keys"))
    }
    val (text, name) = read(store.name, STRING)
    val (number, color) = read(store.color, "I")
    val (_, version) = read(store.version, "I")
    if (color.iconKey() == version.iconKey()) noIcon("the color and the version have the same key")
    val preferences = classDefBy(text.definingClass)
    fun put(key: String, value: String) = preferences.methods.singleOrNull { it.returnType == "V" && it.takes() == listOf(key, value) }?.smali()
        ?: noIcon("expected one ($key, $value) in ${preferences.type}")
    val field = store.old.fields.singleOrNull { it.type == preferences.type } ?: noIcon("${store.old.type} has no single ${preferences.type}")
    // The old form holds the icon for driving only.
    val modes = store.old.same(store.version).iconCode().mapNotNull { it.iconField() }.filter { it.type == store.mode }.map { it.iconKey() }.distinct()
    val drive = modes.singleOrNull() ?: noIcon("expected one travel mode in ${store.old.type}, found $modes")
    return IconPreferences(
        field.iconKey(), drive, name.iconKey(), color.iconKey(), version.iconKey(), number.smali(), put(name.type, STRING), put(number.takes()[0], "I"),
    )
}

// The old form's method for a new name: color and version first, since the displayer hears of the name and the color.
private fun BytecodePatchContext.oldFormWriter(store: IconStore): MutableMethod {
    val preferences = iconPreferences(store)
    val empty = store.old.writer(store.set)
    return ImmutableMethod(
        store.old.type, empty.name, empty.parameterTypes.map { ImmutableMethodParameter(it.toString(), null, null) }, "V",
        empty.accessFlags, null, null, MutableMethodImplementation(6),
    ).toMutable().apply {
        addInstructionsWithLabels(
            0,
            """
                sget-object v0, ${preferences.drive}
                if-ne p2, v0, :morphe_other_mode
                iget-object v0, p0, ${preferences.field}
                sget-object v1, ${preferences.color}
                const/4 v2, 0x0
                invoke-interface { v0, v1, v2 }, ${preferences.putNumber}
                sget-object v1, ${preferences.version}
                invoke-virtual { p1 }, $STRING->isEmpty()Z
                move-result v2
                xor-int/lit8 v2, v2, 0x1
                invoke-interface { v0, v1, v2 }, ${preferences.putNumber}
                sget-object v1, ${preferences.name}
                invoke-interface { v0, v1, p1 }, ${preferences.putText}
                :morphe_other_mode
                return-void
            """.trimIndent(),
        )
    }
}

private class IconWrite(val method: Method, val index: Int, val smali: String)

// The new form: right after it puts the name in the travel mode's message, the version and the color go in too.
private fun BytecodePatchContext.newFormWrite(store: IconStore): IconWrite {
    val set = store.new.writer(store.set)
    val code = set.iconCode()
    val registers = set.implementation!!.registerCount
    val text = registers - 2
    if (registers > 16) noIcon("$set has $registers registers")
    val index = code.indices.singleOrNull {
        code[it].opcode == Opcode.IPUT_OBJECT && (code[it] as TwoRegisterInstruction).registerA == text && code[it].iconField()?.type == STRING
    } ?: noIcon("expected one store of the name in $set")
    val nameField = code[index].iconField()!!
    val message = (code[index] as TwoRegisterInstruction).registerB
    // Just before: the message's bits of the values it has, "bits = bits | 1".
    val bits = code[index - 1].takeIf { it.opcode == Opcode.IPUT }?.iconField()
    val spare = (code[index - 1] as? TwoRegisterInstruction)?.registerA
    if (bits?.definingClass != nameField.definingClass || spare == null || (code[index - 1] as TwoRegisterInstruction).registerB != message ||
        code[index - 3].opcode != Opcode.IGET || code[index - 3].iconField()?.iconKey() != bits.iconKey()
    ) {
        noIcon("unexpected code before the name in $set")
    }
    if (code.drop(index + 1).any { spare in it.iconRegisters() } || jumpTargets(set, code).any { it > index }) {
        noIcon("v$spare is not free after the name in $set")
    }

    // Maps' own copy of the old preferences into such a message tells the fields and their bits.
    val preferences = iconPreferences(store)
    val copies = store.new.methods.filter { it.returnType == nameField.definingClass && it.parameterTypes.isEmpty() }
    val copy = copies.singleOrNull()?.iconCode() ?: noIcon("expected one copy of the old preferences in ${store.new.type}, found $copies")
    fun copied(key: String): Pair<FieldReference, Int> {
        val at = copy.indices.singleOrNull { copy[it].opcode == Opcode.SGET_OBJECT && copy[it].iconField()?.iconKey() == key }
            ?: noIcon("expected one read of $key in ${copies.single()}")
        // "value = preferences.get(key, 0)": the first call after the key, which takes the key's register.
        val result = (at + 1 until copy.size).first { copy[it].opcode == Opcode.MOVE_RESULT }
        val call = copy[result - 1]
        if (call.iconCall()?.smali() != preferences.getNumber || (call as FiveRegisterInstruction).registerD != (copy[at] as OneRegisterInstruction).registerA) {
            noIcon("no value of $key in ${copies.single()}")
        }
        val value = (copy[result] as OneRegisterInstruction).registerA
        val put = (result + 1 until copy.size).firstOrNull {
            (copy[it].opcode.setsRegister() || copy[it].opcode == Opcode.IPUT) && (copy[it] as OneRegisterInstruction).registerA == value
        }
        val field = put?.let { copy[it] }?.takeIf { it.opcode == Opcode.IPUT }?.iconField()
        val or = put?.let { copy[it - 2] }?.takeIf { it.opcode == Opcode.OR_INT_LIT8 } as? NarrowLiteralInstruction
        val mark = put?.let { copy[it - 1] }?.takeIf { it.opcode == Opcode.IPUT }?.iconField()
        if (field?.definingClass != nameField.definingClass || field.type != "I" || or == null || mark?.iconKey() != bits.iconKey() ||
            Integer.bitCount(or.narrowLiteral) != 1 || or.narrowLiteral !in 2..64
        ) {
            noIcon("unexpected copy of $key in ${copies.single()}")
        }
        return field to or.narrowLiteral
    }
    val (versionField, versionBit) = copied(preferences.version)
    val (colorField, colorBit) = copied(preferences.color)
    if (versionField.iconKey() == colorField.iconKey() || versionBit == colorBit) noIcon("the color and the version share a field")
    return IconWrite(
        set, index + 1,
        """
            invoke-virtual { v$text }, $STRING->isEmpty()Z
            move-result v$spare
            xor-int/lit8 v$spare, v$spare, 0x1
            iput v$spare, v$message, ${versionField.iconKey()}
            const/4 v$spare, 0x0
            iput v$spare, v$message, ${colorField.iconKey()}
            iget v$spare, v$message, ${bits.iconKey()}
            or-int/lit8 v$spare, v$spare, 0x${Integer.toHexString(versionBit or colorBit)}
            iput v$spare, v$message, ${bits.iconKey()}
        """.trimIndent(),
    )
}

private fun BytecodePatchContext.addController(displayer: IconDisplayer, store: IconStore) {
    val type = displayer.type.type
    fun method(name: String, parameters: List<String>, returnType: String, registers: Int, smali: String) = ImmutableMethod(
        type, name, parameters.map { ImmutableMethodParameter(it, null, null) }, returnType,
        AccessFlags.PUBLIC.value or AccessFlags.FINAL.value, null, null, MutableMethodImplementation(registers),
    ).toMutable().apply { addInstructions(0, smali.trimIndent()) }
    // The store and the current travel mode, as in Maps' own start.
    val storeAndMode = """
                iget-object v0, p0, ${store.field}
                iget-object v1, p0, ${store.modeField}
                invoke-virtual { v1 }, ${store.modeSource}
                move-result-object v1"""
    val added = listOf(
        method(
            "morpheIcon", emptyList(), STRING, 3,
            """$storeAndMode
                invoke-interface { v0, v1 }, ${store.name.smali()}
                move-result-object v0
                return-object v0
            """,
        ),
        method(
            "morpheSetIcon", listOf(STRING), "V", 4,
            """$storeAndMode
                invoke-interface { v0, p1, v1 }, ${store.set.smali()}
                return-void
            """,
        ),
        method(
            "morpheShowIcon", emptyList(), "V", 1,
            """
                invoke-virtual { p0 }, ${displayer.start.smali()}
                return-void
            """,
        ),
        method(
            "morpheMarker", emptyList(), "Ljava/lang/Object;", 2,
            """
                invoke-virtual { p0 }, ${displayer.current.smali()}
                move-result-object v0
                invoke-interface { v0 }, ${displayer.marker.smali()}
                move-result-object v0
                return-object v0
            """,
        ),
    )
    // The extension's interface has exactly these methods.
    val wanted = classDefByOrNull(ICON_CONTROLLER)?.methods?.map { it.name to it.returnType }?.toSet()
    if (wanted != added.map { it.name to it.returnType }.toSet()) noIcon("the extension's controller has the methods $wanted")
    mutableMethodOf(displayer.start).addInstructions(0, "invoke-static/range { p0 .. p0 }, $VEHICLE_ICON->started($ICON_CONTROLLER)V")
    mutableMethodOf(displayer.stop).addInstructions(0, "invoke-static/range { p0 .. p0 }, $VEHICLE_ICON->stopped($ICON_CONTROLLER)V")
    val mutable = mutableClassDefBy(displayer.type)
    mutable.interfaces.add(ICON_CONTROLLER)
    mutable.methods.addAll(added)
}
