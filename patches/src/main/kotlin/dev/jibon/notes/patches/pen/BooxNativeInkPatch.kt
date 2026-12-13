package dev.jibon.notes.patches.pen

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.intOption
import app.morphe.patcher.patch.stringOption
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import app.morphe.patcher.util.returnEarly
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import dev.jibon.notes.patches.compat.frameworkCompatPatch
import dev.jibon.notes.patches.shared.Constants.COMPATIBILITY_NOTES
import dev.jibon.notes.patches.shared.featureFingerprint

/** The note canvas: a FrameLayout around Samsung's writing view, it sees every touch and hover on the page. */
private const val COMPOSER = "Lcom/samsung/android/sdk/composer/SpenComposer;"
private const val INK = "Lsamsungcompat/BooxNativeInk;"
private const val MOTION_EVENT = "Landroid/view/MotionEvent;"
/** Applies the eraser settings to the native engine, which keeps them; its getter only returns defaults. */
private const val WRITING_VIEW_MANAGER = "Lcom/samsung/android/sdk/composer/writing/SpenNoteWritingViewManager;"
private const val REMOVER_INFO = "Lcom/samsung/android/sdk/pen/SpenSettingRemoverInfo;"

@Suppress("unused")
val booxNativeInkPatch = bytecodePatch(
    name = "BOOX native ink",
    description = "On BOOX E-Ink tablets, the firmware draws the live pen ink straight from the digitizer, like " +
        "BOOX's own Notes app, instead of the ink trailing the pen. Samsung Notes still records and saves every " +
        "stroke; its rendering takes over when the pen rests. Pen tool only. Does nothing on other devices.",
    default = false,
) {
    compatibleWith(COMPATIBILITY_NOTES)
    dependsOn(frameworkCompatPatch)

    val inkMode by stringOption(
        key = "inkMode",
        default = "firmware",
        values = mapOf(
            "Firmware pen renderer (lowest latency)" to "firmware",
            "Direct E-Ink drawing from the app (older firmware)" to "app",
        ),
        title = "Ink mode",
        description = "Firmware: the BOOX firmware draws from the digitizer itself (TouchHelper's SF render), and " +
            "the patch reads the pen points from the digitizer and passes them on to Notes. App: Notes passes each pen point to the E-Ink " +
            "driver (Onyx scribble API); current firmware shows that ink only when the pen rests. " +
            "Switch without re-patching: adb shell setprop debug.booxink.mode firmware|app|off",
        required = true,
    )
    val idleDelay by intOption(
        key = "idleDelay",
        default = 800,
        values = mapOf("Short (500 ms)" to 500, "Normal (800 ms)" to 800, "Long (1500 ms)" to 1500),
        title = "Hand-back delay",
        description = "Milliseconds the pen rests on nothing before Samsung's rendering replaces the firmware ink. " +
            "Shorter shows Samsung's exact pen sooner, longer refreshes less while writing.",
        required = true,
    )

    execute {
        featureFingerprint("booxInkMode").method.returnEarly(if (inkMode == "app") 2 else 1)
        featureFingerprint("booxInkIdleMs").method.returnEarly(idleDelay!!.coerceIn(100, 10_000))

        mutableClassDefBy(COMPOSER).apply {
            fun findMethod(name: String) = methods.firstOrNull { method ->
                method.name == name && method.returnType == "Z" &&
                    method.parameterTypes.map { it.toString() } == listOf(MOTION_EVENT)
            }

            // Touch: SpenComposer has no dispatchTouchEvent of its own (onTouchEvent only runs for events its child
            // views leave unhandled), so add one that reports the event, then dispatches it as before, unless the
            // hook consumes it (a real pen event for a stroke the BOOX pen reader already passes on).
            if (findMethod("dispatchTouchEvent") != null) {
                throw PatchException("SpenComposer already has a dispatchTouchEvent; the touch hook needs updating")
            } else {
                methods.add(
                    ImmutableMethod(
                        type, "dispatchTouchEvent",
                        listOf(ImmutableMethodParameter(MOTION_EVENT, null, null)),
                        "Z", AccessFlags.PUBLIC.value, null, null,
                        MutableMethodImplementation(3),
                    ).toMutable().apply {
                        addInstructions(
                            0,
                            """
                                invoke-static {p0, p1}, $INK->onTouch(Landroid/view/View;$MOTION_EVENT)Z
                                move-result v0
                                if-eqz v0, :dispatch
                                return v0
                                :dispatch
                                invoke-super {p0, p1}, $superclass->dispatchTouchEvent($MOTION_EVENT)Z
                                move-result v0
                                return v0
                            """,
                        )
                    },
                )
            }

            // Hover: arms the firmware ink while the pen approaches, disarms when it leaves the canvas.
            val hover = findMethod("dispatchHoverEvent")
                ?: throw PatchException("SpenComposer.dispatchHoverEvent not found")
            hover.addInstruction(0, "invoke-static {p0, p1}, $INK->onHover(Landroid/view/View;$MOTION_EVENT)V")
        }

        // Eraser settings: remembered as Samsung applies them, for the eraser's live trail width and mode.
        mutableClassDefBy(WRITING_VIEW_MANAGER).methods.firstOrNull { method ->
            method.name == "setRemoverSettingInfo" && method.returnType == "V" &&
                method.parameterTypes.map { it.toString() } == listOf(REMOVER_INFO)
        }?.addInstruction(0, "invoke-static {p1}, $INK->onRemoverSettings(Ljava/lang/Object;)V")
            ?: throw PatchException("SpenNoteWritingViewManager.setRemoverSettingInfo not found")
    }
}
