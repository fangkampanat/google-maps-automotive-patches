package app.morphe.patches.mapsautomotive

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import java.util.logging.Logger

// Maps' inertial stage (dead reckoning between GPS fixes) starts only with an uncalibrated gyroscope (type 16) or a
// limited-axes one, and registers no motion sensor without, as on BYD DiLink 3. Its input class (ohz in
// 26.10.120003.E) implements SensorEventListener2 and holds "android.sensor.gyroscope_limited_axes_uncalibrated"; this
// anchor and the type mapping come from PR #17 (a BYD Seal owner). The patch:
// - routes every SensorManager.getDefaultSensor(int) of the class's constructor through MotionSensors.defaultSensor;
//   on a BYD with the car's fixed IMU (smi230), it gives the gyroscope for type 16 and the accelerometer for type 1,
//   and gravity and linear acceleration are absent (Android builds them from the screen's IMU, on other axes);
//   otherwise, or with the feature switch off, Maps' own sensors;
// - routes every Sensor.getType() of the class through MotionSensors.type (the car's gyroscope reads as type 16);
// - calls MotionSensors.onEvent at the start of onSensorChanged (turns BYD's turned accelerometer values back);
// - routes the registerListener(listener, sensor, int, int, Handler) calls of the one method that reads the class's
//   Sensor fields (Maps' inertial start, nzp.q) through MotionSensors.register (the car's pair at 20 ms).
// Required: one such class, a getDefaultSensor(16) in its constructor, getType() in onSensorChanged and
// onFlushCompleted, an onSensorChanged whose first instruction no branch reaches, and one start method calling
// registerListener; else the patch fails.

private const val MOTION_SENSORS_CLASS = "Lapp/morphe/extension/mapsautomotive/patches/MotionSensors;"
private const val LIMITED_AXES_GYRO = "android.sensor.gyroscope_limited_axes_uncalibrated"
private const val SENSOR = "Landroid/hardware/Sensor;"
private const val SENSOR_MANAGER = "Landroid/hardware/SensorManager;"
private const val SENSOR_EVENT = "Landroid/hardware/SensorEvent;"
private const val SENSOR_LISTENER = "Landroid/hardware/SensorEventListener;"
private const val HANDLER = "Landroid/os/Handler;"
private const val GET_DEFAULT_SENSOR = "$SENSOR_MANAGER->getDefaultSensor(I)$SENSOR"
private const val GET_TYPE = "$SENSOR->getType()I"
private const val REGISTER_LISTENER = "$SENSOR_MANAGER->registerListener($SENSOR_LISTENER${SENSOR}II$HANDLER)Z"
private const val TYPE_GYROSCOPE_UNCALIBRATED = 16
private val motionLogger = Logger.getLogger("app.morphe.patches.mapsautomotive.BydMotionSensorsPatch")

@Suppress("unused")
val bydMotionSensorsPatch = bytecodePatch(
    name = "BYD motion sensors",
    description = "On BYD DiLink 3 cars with the Dolphin's motion sensors, Maps' dead reckoning between GPS fixes " +
        "uses the car's gyroscope and accelerometer. Tested on a Dolphin only.",
    default = true,
) {
    compatibleWith(compatibility)
    dependsOn(automotiveMicroGPatch)

    execute {
        requireExtensionMethod(MOTION_SENSORS_CLASS, "defaultSensor", listOf(SENSOR_MANAGER, "I"), SENSOR)
        requireExtensionMethod(MOTION_SENSORS_CLASS, "type", listOf(SENSOR), "I")
        requireExtensionMethod(MOTION_SENSORS_CLASS, "onEvent", listOf(SENSOR_EVENT), "V")
        requireExtensionMethod(
            MOTION_SENSORS_CLASS, "register", listOf(SENSOR_MANAGER, SENSOR_LISTENER, SENSOR, "I", "I", HANDLER), "Z",
        )
        val input = inertialInput()
        routeDefaultSensors(input)
        routeSensorTypes(input)
        hookSensorEvents(input)
        routeRegistrations(input)
        IncludedFeatures.features += "motion_sensors"
    }
}

// The class implementing SensorEventListener2 that holds the limited-axes gyroscope's string type.
private fun BytecodePatchContext.inertialInput(): ClassDef {
    val found = mutableListOf<ClassDef>()
    classDefForEach { classDef ->
        if (classDef.type.startsWith("Lapp/morphe/")) return@classDefForEach
        if ("Landroid/hardware/SensorEventListener2;" !in classDef.interfaces) return@classDefForEach
        val holds = classDef.methods.any { method ->
            method.implementation?.instructions?.any {
                ((it as? ReferenceInstruction)?.reference as? StringReference)?.string == LIMITED_AXES_GYRO
            } == true
        }
        if (holds) found += classDef
    }
    return found.singleOrNull()
        ?: throw PatchException("Expected one inertial input class, found ${found.joinToString { it.type }}")
}

// The literal the last write of [register] before [index] loads, or null when that write is not a literal.
private fun literalBefore(code: List<Instruction>, index: Int, register: Int): Int? {
    for (i in index - 1 downTo 0) {
        val instruction = code[i]
        if (instruction.opcode.setsRegister() && (instruction as? OneRegisterInstruction)?.registerA == register) {
            return (instruction as? NarrowLiteralInstruction)?.narrowLiteral
        }
    }
    return null
}

private fun BytecodePatchContext.routeDefaultSensors(input: ClassDef) {
    val constructors = input.methods.filter { it.name == "<init>" }
    val types = mutableListOf<Int?>()
    constructors.forEach { constructor ->
        val mutable = mutableMethodOf(constructor)
        val code = mutable.implementation!!.instructions.toList()
        code.indices.filter { memberKey(code[it]) == GET_DEFAULT_SENSOR }.forEach { index ->
            val call = code[index] as? FiveRegisterInstruction
            if (call == null || call.opcode != Opcode.INVOKE_VIRTUAL || call.registerCount != 2) {
                throw PatchException("Unexpected getDefaultSensor call at $index in ${input.type} constructor")
            }
            types += literalBefore(code, index, call.registerD)
            mutable.replaceInstruction(
                index,
                "invoke-static { v${call.registerC}, v${call.registerD} }, " +
                    "$MOTION_SENSORS_CLASS->defaultSensor(${SENSOR_MANAGER}I)$SENSOR",
            )
        }
    }
    if (TYPE_GYROSCOPE_UNCALIBRATED !in types) {
        throw PatchException("Expected getDefaultSensor($TYPE_GYROSCOPE_UNCALIBRATED) in ${input.type}'s constructor, found types $types")
    }
    motionLogger.info("Motion sensors: ${input.type} constructor, getDefaultSensor of types $types routed")
}

private fun BytecodePatchContext.routeSensorTypes(input: ClassDef) {
    val routed = mutableMapOf<String, Int>()
    input.methods.forEach { method ->
        if (method.implementation == null) return@forEach
        val mutable = mutableMethodOf(method)
        val code = mutable.implementation!!.instructions.toList()
        code.indices.filter { memberKey(code[it]) == GET_TYPE }.forEach { index ->
            val call = code[index] as? FiveRegisterInstruction
            if (call == null || call.opcode != Opcode.INVOKE_VIRTUAL || call.registerCount != 1) {
                throw PatchException("Unexpected getType call at $index in ${input.type}->${method.name}")
            }
            mutable.replaceInstruction(index, "invoke-static { v${call.registerC} }, $MOTION_SENSORS_CLASS->type($SENSOR)I")
            routed[method.name] = (routed[method.name] ?: 0) + 1
        }
    }
    if (routed.keys.containsAll(listOf("onSensorChanged", "onFlushCompleted")).not()) {
        throw PatchException("Expected getType() in onSensorChanged and onFlushCompleted of ${input.type}, found $routed")
    }
    motionLogger.info("Motion sensors: getType() routed in $routed")
}

private fun BytecodePatchContext.hookSensorEvents(input: ClassDef) {
    val method = input.methods.singleOrNull {
        it.name == "onSensorChanged" && it.returnType == "V" && it.parameterTypes.map { type -> type.toString() } == listOf(SENSOR_EVENT)
    } ?: throw PatchException("No onSensorChanged in ${input.type}")
    val mutable = mutableMethodOf(method)
    // Code inserted before a branch target would be skipped by that branch.
    if (mutable.implementation!!.instructions.first().location.labels.isNotEmpty()) {
        throw PatchException("${input.type}->onSensorChanged starts with a branch target")
    }
    mutable.addInstructions(0, "invoke-static/range { p1 .. p1 }, $MOTION_SENSORS_CLASS->onEvent($SENSOR_EVENT)V")
    motionLogger.info("Motion sensors: MotionSensors.onEvent at the start of ${input.type}->onSensorChanged")
}

private fun BytecodePatchContext.routeRegistrations(input: ClassDef) {
    // Maps' inertial start: the one method outside the class that reads one of its Sensor fields and registers.
    val starts = mutableListOf<Method>()
    classDefForEach { classDef ->
        if (classDef.type == input.type || classDef.type.startsWith("Lapp/morphe/")) return@classDefForEach
        classDef.methods.forEach { method ->
            val code = method.implementation?.instructions ?: return@forEach
            val readsSensor = code.any { instruction ->
                instruction.opcode == Opcode.IGET_OBJECT &&
                    ((instruction as ReferenceInstruction).reference as FieldReference).let {
                        it.definingClass == input.type && it.type == SENSOR
                    }
            }
            if (readsSensor && code.any { memberKey(it) == REGISTER_LISTENER }) starts += method
        }
    }
    val start = starts.singleOrNull()
        ?: throw PatchException("Expected one inertial start registering ${input.type}'s sensors, found ${starts.joinToString()}")
    val mutable = mutableMethodOf(start)
    val code = mutable.implementation!!.instructions.toList()
    val sites = code.indices.filter { memberKey(code[it]) == REGISTER_LISTENER }
    sites.forEach { index ->
        val call = code[index] as? RegisterRangeInstruction
        if (call == null || call.opcode != Opcode.INVOKE_VIRTUAL_RANGE || call.registerCount != 6) {
            throw PatchException("Unexpected registerListener call at $index in ${start.definingClass}->${start.name}")
        }
        val first = call.startRegister
        mutable.replaceInstruction(
            index,
            "invoke-static/range { v$first .. v${first + 5} }, " +
                "$MOTION_SENSORS_CLASS->register($SENSOR_MANAGER$SENSOR_LISTENER${SENSOR}II$HANDLER)Z",
        )
    }
    motionLogger.info("Motion sensors: ${sites.size} registerListener call(s) in ${start.definingClass}->${start.name} routed")
}
