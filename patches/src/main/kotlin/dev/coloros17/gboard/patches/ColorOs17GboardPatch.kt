package dev.coloros17.gboard.patches

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.mutableClassDefByOrNull
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import java.util.logging.Logger

private const val INPUT_VIEW_CLASS =
    "Lcom/google/android/libraries/inputmethod/inputview/InputView;"
private const val SOFT_KEY_VIEW_CLASS =
    "Lcom/google/android/libraries/inputmethod/widgets/SoftKeyView;"
private const val BASIC_POPUP_VIEW_CLASS =
    "Lcom/google/android/libraries/inputmethod/popup/BasicPopupView;"
private const val SILK_RECT_POPUP_VIEW_CLASS =
    "Lcom/google/android/libraries/inputmethod/popup/SilkRectangularPopupView;"
private const val MATERIAL_RECT_POPUP_VIEW_CLASS =
    "Lcom/google/android/libraries/inputmethod/popup/MaterialRectangularPopupView;"
private const val ACCESS_POINTS_PANEL_CLASS =
    "Lcom/google/android/libraries/inputmethod/accesspoint/widget/AccessPointsPanelV2;"
private const val KEYBOARD_HOLDER_CLASS =
    "Lcom/google/android/libraries/inputmethod/widgets/KeyboardHolder;"

private const val KEYBOARD_RUNTIME =
    "Ldev/coloros17/gboard/extension/runtime/ColorOs17KeyboardRuntime;"
private const val MOTION_RUNTIME =
    "Ldev/coloros17/gboard/extension/motion/ColorOs17MotionRuntime;"
private const val POPUP_RUNTIME =
    "Ldev/coloros17/gboard/extension/motion/ColorOs17PopupRuntime;"

private const val LAUNCH_JETSON_IME_KEYCODE = -10217
private const val VOICE_IME_UTILS_MARKER =
    "com/google/android/apps/inputmethod/libs/voiceime/VoiceImeUtils"
private const val ACCESSORY_MODE_MANAGER_MARKER =
    "com/google/android/libraries/inputmethod/accessory/AccessoryInputModeManager"
private const val UNDO_CHIP_MARKER =
    "latestUndoRange is null, cannot prepare chip."
private val PATCH_LOGGER: Logger = Logger.getLogger("ColorOs17GboardPatch")

@Suppress("unused")
val colorOs17UiPatch = patch(
    name = "ColorOS 17 UI & Glass",
    description = "Transforms Gboard with ColorOS 17 frosted glass backdrop blur, luminous top/bottom contour glow, dynamic wallpaper Monet Enter accent, 120fps spring key press & neighbor glow animations, minimal monochrome key popups, ColorOS icons & typography, full sub-panel glass theming, optional O-Haptics, and a live customization screen. Works standalone or stacked alongside jasonwu1994/Gboard-patches.",
    default = true,
) {
    compatibleWith(Constants.COMPATIBILITY_GBOARD)

    dependsOn(colorOs17SettingsResourcePatch)

    extendWith("extensions/coloros17-gboard.mpe")

    execute {
        // 1. InputView lifecycle hooks (live backdrop blur, contour glow, keycaps, Monet Enter, seamless nav)
        val inputView = mutableClassDefBy(INPUT_VIEW_CLASS)
        hookOrAddOverride(
            targetClass = inputView,
            methodName = "onAttachedToWindow",
            parameterTypes = emptyList(),
            accessFlags = AccessFlags.PROTECTED.value,
            registerCount = 1,
            superCall = { superType -> "invoke-super {p0}, $superType->onAttachedToWindow()V" },
            hookInvocation = "invoke-static {p0}, $KEYBOARD_RUNTIME->onInputViewAttached(Landroid/view/View;)V",
            hookBeforeSuper = false,
        )
        hookOrAddOverride(
            targetClass = inputView,
            methodName = "onDetachedFromWindow",
            parameterTypes = emptyList(),
            accessFlags = AccessFlags.PROTECTED.value,
            registerCount = 1,
            superCall = { superType -> "invoke-super {p0}, $superType->onDetachedFromWindow()V" },
            hookInvocation = "invoke-static {p0}, $KEYBOARD_RUNTIME->onInputViewDetached(Landroid/view/View;)V",
            hookBeforeSuper = true,
        )
        hookOrAddOverride(
            targetClass = inputView,
            methodName = "onWindowVisibilityChanged",
            parameterTypes = listOf("I"),
            accessFlags = AccessFlags.PROTECTED.value,
            registerCount = 2,
            superCall = { superType -> "invoke-super {p0, p1}, $superType->onWindowVisibilityChanged(I)V" },
            hookInvocation = "invoke-static {p0, p1}, $KEYBOARD_RUNTIME->onInputViewWindowVisibilityChanged(Landroid/view/View;I)V",
            hookBeforeSuper = false,
        )
        hookOrAddBooleanOverride(
            targetClass = inputView,
            methodName = "dispatchTouchEvent",
            parameterTypes = listOf("Landroid/view/MotionEvent;"),
            accessFlags = AccessFlags.PUBLIC.value,
            registerCount = 3,
            superCall = { superType -> "invoke-super {p0, p1}, $superType->dispatchTouchEvent(Landroid/view/MotionEvent;)Z" },
            hookInvocation = "invoke-static {p0, p1}, $MOTION_RUNTIME->onInputViewTouchEvent(Landroid/view/View;Landroid/view/MotionEvent;)Z",
        )

        // 2. SoftKeyView touch & press hooks (120fps spring squeeze, AGSL fingertip spotlight, O-Haptics 490)
        val softKeyView = mutableClassDefBy(SOFT_KEY_VIEW_CLASS)
        hookOrAddOverride(
            targetClass = softKeyView,
            methodName = "setPressed",
            parameterTypes = listOf("Z"),
            accessFlags = AccessFlags.PUBLIC.value,
            registerCount = 2,
            superCall = { superType -> "invoke-super {p0, p1}, $superType->setPressed(Z)V" },
            hookInvocation = "invoke-static {p0, p1}, $MOTION_RUNTIME->onKeyPressedChanged(Landroid/view/View;Z)V",
            hookBeforeSuper = false,
        )
        hookOrAddOverride(
            targetClass = softKeyView,
            methodName = "drawableHotspotChanged",
            parameterTypes = listOf("F", "F"),
            accessFlags = AccessFlags.PUBLIC.value,
            registerCount = 3,
            superCall = { superType -> "invoke-super {p0, p1, p2}, $superType->drawableHotspotChanged(FF)V" },
            hookInvocation = "invoke-static {p0, p1, p2}, $MOTION_RUNTIME->onKeyHotspotChanged(Landroid/view/View;FF)V",
            hookBeforeSuper = false,
        )

        // 3. PopupView hooks (minimal monochrome key preview popups and frosted multi-choice strips)
        for (popupClassName in listOf(BASIC_POPUP_VIEW_CLASS, SILK_RECT_POPUP_VIEW_CLASS, MATERIAL_RECT_POPUP_VIEW_CLASS)) {
            val popupView = mutableClassDefBy(popupClassName)
            hookOrAddOverride(
                targetClass = popupView,
                methodName = "onAttachedToWindow",
                parameterTypes = emptyList(),
                accessFlags = AccessFlags.PROTECTED.value,
                registerCount = 1,
                superCall = { superType -> "invoke-super {p0}, $superType->onAttachedToWindow()V" },
                hookInvocation = "invoke-static {p0}, $POPUP_RUNTIME->onPopupAttached(Landroid/view/View;)V",
                hookBeforeSuper = false,
            )
            hookOrAddOverride(
                targetClass = popupView,
                methodName = "onVisibilityChanged",
                parameterTypes = listOf("Landroid/view/View;", "I"),
                accessFlags = AccessFlags.PROTECTED.value,
                registerCount = 3,
                superCall = { superType -> "invoke-super {p0, p1, p2}, $superType->onVisibilityChanged(Landroid/view/View;I)V" },
                hookInvocation = "invoke-static {p0, p2}, $POPUP_RUNTIME->onPopupVisibilityChanged(Landroid/view/View;I)V",
                hookBeforeSuper = false,
            )
        }

        // 4. AccessPointsPanelV2 hooks (Toolbox overflow menu: Settings, Sticker, GIF, Theme, One-handed, Text editing)
        val panelClass = mutableClassDefBy(ACCESS_POINTS_PANEL_CLASS)
        hookOrAddOverride(
            targetClass = panelClass,
            methodName = "onAttachedToWindow",
            parameterTypes = emptyList(),
            accessFlags = AccessFlags.PROTECTED.value,
            registerCount = 1,
            superCall = { superType -> "invoke-super {p0}, $superType->onAttachedToWindow()V" },
            hookInvocation = "invoke-static {p0}, $KEYBOARD_RUNTIME->onAccessPointsPanelAttached(Landroid/view/View;)V",
            hookBeforeSuper = false,
        )
        hookOrAddOverride(
            targetClass = panelClass,
            methodName = "onVisibilityChanged",
            parameterTypes = listOf("Landroid/view/View;", "I"),
            accessFlags = AccessFlags.PROTECTED.value,
            registerCount = 3,
            superCall = { superType -> "invoke-super {p0, p1, p2}, $superType->onVisibilityChanged(Landroid/view/View;I)V" },
            hookInvocation = "invoke-static {p0, p2}, $KEYBOARD_RUNTIME->onAccessPointsPanelVisibilityChanged(Landroid/view/View;I)V",
            hookBeforeSuper = false,
        )

        // 5. KeyboardHolder hooks (floating keyboard hosted via PopupKeyboardViewHolderProviderWrapper
        // outside InputView; docked KeyboardHolder instances are ignored at runtime via isInsideInputView).
        mutableClassDefByOrNull(KEYBOARD_HOLDER_CLASS)?.let { keyboardHolder ->
            hookOrAddOverride(
                targetClass = keyboardHolder,
                methodName = "onAttachedToWindow",
                parameterTypes = emptyList(),
                accessFlags = AccessFlags.PROTECTED.value,
                registerCount = 1,
                superCall = { superType -> "invoke-super {p0}, $superType->onAttachedToWindow()V" },
                hookInvocation = "invoke-static {p0}, $KEYBOARD_RUNTIME->onFloatingHostAttached(Landroid/view/View;)V",
                hookBeforeSuper = false,
            )
            hookOrAddOverride(
                targetClass = keyboardHolder,
                methodName = "onDetachedFromWindow",
                parameterTypes = emptyList(),
                accessFlags = AccessFlags.PROTECTED.value,
                registerCount = 1,
                superCall = { superType -> "invoke-super {p0}, $superType->onDetachedFromWindow()V" },
                hookInvocation = "invoke-static {p0}, $KEYBOARD_RUNTIME->onFloatingHostDetached(Landroid/view/View;)V",
                hookBeforeSuper = true,
            )
            hookOrAddOverride(
                targetClass = keyboardHolder,
                methodName = "onWindowVisibilityChanged",
                parameterTypes = listOf("I"),
                accessFlags = AccessFlags.PROTECTED.value,
                registerCount = 2,
                superCall = { superType -> "invoke-super {p0, p1}, $superType->onWindowVisibilityChanged(I)V" },
                hookInvocation = "invoke-static {p0, p1}, $KEYBOARD_RUNTIME->onFloatingHostWindowVisibilityChanged(Landroid/view/View;I)V",
                hookBeforeSuper = false,
            )
            hookOrAddBooleanOverride(
                targetClass = keyboardHolder,
                methodName = "dispatchTouchEvent",
                parameterTypes = listOf("Landroid/view/MotionEvent;"),
                accessFlags = AccessFlags.PUBLIC.value,
                registerCount = 3,
                superCall = { superType -> "invoke-super {p0, p1}, $superType->dispatchTouchEvent(Landroid/view/MotionEvent;)Z" },
                hookInvocation = "invoke-static {p0, p1}, $MOTION_RUNTIME->onFloatingHostTouchEvent(Landroid/view/View;Landroid/view/MotionEvent;)Z",
            )
        }

        // 6. Optional direct LAUNCH_JETSON_IME (-10217) bridge so hold-spacebar triggers Rambler
        // even when the mic button has been removed from the toolbar. Never fail patching if a
        // future Gboard version changes these internal markers.
        try {
            installDirectRamblerBridge()
        } catch (t: Throwable) {
            PATCH_LOGGER.warning("Direct Rambler bridge skipped: ${t.message}")
        }
    }
}

private fun hookOrAddOverride(
    targetClass: MutableClass,
    methodName: String,
    parameterTypes: List<String>,
    accessFlags: Int,
    registerCount: Int,
    superCall: (String) -> String,
    hookInvocation: String,
    hookBeforeSuper: Boolean,
) {
    val existing = targetClass.methods.firstOrNull {
        it.name == methodName && it.returnType == "V" && it.parameterTypes.map { p -> p.toString() } == parameterTypes
    }
    if (existing != null) {
        existing.addInstructions(0, hookInvocation)
        return
    }

    val superType = targetClass.superclass
        ?: error("Class ${targetClass.type} has no superclass")
    val body = if (hookBeforeSuper) {
        """
            $hookInvocation
            ${superCall(superType)}
            return-void
        """.trimIndent()
    } else {
        """
            ${superCall(superType)}
            $hookInvocation
            return-void
        """.trimIndent()
    }

    val method = ImmutableMethod(
        targetClass.type,
        methodName,
        parameterTypes.map { ImmutableMethodParameter(it, emptySet(), null) },
        "V",
        accessFlags,
        emptySet(),
        emptySet(),
        ImmutableMethodImplementation(
            registerCount,
            emptyList(),
            emptyList(),
            emptyList(),
        ),
    ).toMutable()

    method.addInstructions(0, body)
    targetClass.methods.add(method)
}

private fun hookOrAddBooleanOverride(
    targetClass: MutableClass,
    methodName: String,
    parameterTypes: List<String>,
    accessFlags: Int,
    registerCount: Int,
    superCall: (String) -> String,
    hookInvocation: String,
) {
    val existing = targetClass.methods.firstOrNull {
        it.name == methodName && it.returnType == "Z" && it.parameterTypes.map { p -> p.toString() } == parameterTypes
    }
    if (existing != null) {
        val impl = existing.implementation
        val paramRegs = 1 + parameterTypes.sumOf { if (it == "J" || it == "D") 2 else 1 }
        val localRegs = if (impl != null) impl.registerCount - paramRegs else 0
        if (localRegs >= 1) {
            existing.addInstructions(
                0,
                """
                    $hookInvocation
                    move-result v0
                    if-eqz v0, :cond_pass_touch
                    const/4 v0, 0x1
                    return v0
                    :cond_pass_touch
                """.trimIndent(),
            )
        } else {
            existing.addInstructions(0, hookInvocation)
        }
        return
    }

    val superType = targetClass.superclass
        ?: error("Class ${targetClass.type} has no superclass")
    val body = """
        $hookInvocation
        move-result v0
        if-eqz v0, :cond_pass_touch
        const/4 v0, 0x1
        return v0
        :cond_pass_touch
        ${superCall(superType)}
        move-result v0
        return v0
    """.trimIndent()

    val method = ImmutableMethod(
        targetClass.type,
        methodName,
        parameterTypes.map { ImmutableMethodParameter(it, emptySet(), null) },
        "Z",
        accessFlags,
        emptySet(),
        emptySet(),
        ImmutableMethodImplementation(
            registerCount,
            emptyList(),
            emptyList(),
            emptyList(),
        ),
    ).toMutable()

    method.addInstructions(0, body)
    targetClass.methods.add(method)
}

private data class RamblerDispatchTypes(
    val keyDataType: String,
    val keyDataCtorRef: String,
    val eventFactoryRef: String,
    val eventSourceFieldRef: String,
    val sentinelFieldRef: String,
    val dispatcherType: String,
    val dispatcherSendRef: String,
    val dispatcherSendIsInterface: Boolean,
    val delegateFieldRef: String?,
    val delegateImplType: String?,
    val consumeEventRef: String?,
)

private fun installDirectRamblerBridge() {
    val types = discoverRamblerDispatchTypes()

    val modeMgrDef = classDefByOrNull { cls ->
        cls.containsStringLiteral(ACCESSORY_MODE_MANAGER_MARKER) &&
            cls.methods.any { m -> isStartInputViewSignature(m) }
    } ?: error("AccessoryInputModeManager not found")
    val modeMgrClass = mutableClassDefBy(modeMgrDef)
    val startInputMethod = modeMgrClass.methods.firstOrNull { m -> isStartInputViewSignature(m) }
        ?: error("onStartInputView not found on ${modeMgrClass.type}")

    val (dispatcherOwnerType, dispatcherGetterRef) = findDispatcherGetter(modeMgrClass, types.dispatcherType)

    val runtimeClass = mutableClassDefBy(KEYBOARD_RUNTIME)
    val getterBridge = runtimeClass.methods.firstOrNull {
        it.name == "getDispatcherFromModeManagerHost" && it.parameterTypes.size == 1
    } ?: error("getDispatcherFromModeManagerHost stub not found on $KEYBOARD_RUNTIME")
    val dispatchBridge = runtimeClass.methods.firstOrNull {
        it.name == "dispatchVoiceKeyCodeHost" && it.parameterTypes.size == 3
    } ?: error("dispatchVoiceKeyCodeHost stub not found on $KEYBOARD_RUNTIME")

    val sendOpcode = if (types.dispatcherSendIsInterface) "invoke-interface" else "invoke-virtual"
    val dispatchSmali = if (types.delegateFieldRef != null && types.delegateImplType != null && types.consumeEventRef != null) {
        """
            check-cast p0, ${types.dispatcherType}
            new-instance v0, ${types.keyDataType}
            move v1, p1
            const/4 v2, 0x0
            const-string v3, ""
            const v4, 0x7fffffff
            invoke-direct {v0, v1, v2, v3, v4}, ${types.keyDataCtorRef}
            invoke-static {v0}, ${types.eventFactoryRef}
            move-result-object v0
            if-eqz p2, :skip_sentinel
            sget-object v1, ${types.sentinelFieldRef}
            iput-object v1, v0, ${types.eventSourceFieldRef}
            :skip_sentinel
            iget-object v1, p0, ${types.delegateFieldRef}
            instance-of v2, v1, ${types.delegateImplType}
            if-eqz v2, :fallback_send
            check-cast v1, ${types.delegateImplType}
            invoke-virtual {v1, v0}, ${types.consumeEventRef}
            move-result v0
            return v0
            :fallback_send
            $sendOpcode {p0, v0}, ${types.dispatcherSendRef}
            const/4 v0, 0x1
            return v0
        """.trimIndent()
    } else {
        """
            check-cast p0, ${types.dispatcherType}
            const/16 v1, $LAUNCH_JETSON_IME_KEYCODE
            if-ne p1, v1, :skip_void_send
            new-instance v0, ${types.keyDataType}
            move v1, p1
            const/4 v2, 0x0
            const-string v3, ""
            const v4, 0x7fffffff
            invoke-direct {v0, v1, v2, v3, v4}, ${types.keyDataCtorRef}
            invoke-static {v0}, ${types.eventFactoryRef}
            move-result-object v0
            if-eqz p2, :skip_sentinel
            sget-object v1, ${types.sentinelFieldRef}
            iput-object v1, v0, ${types.eventSourceFieldRef}
            :skip_sentinel
            $sendOpcode {p0, v0}, ${types.dispatcherSendRef}
            const/4 v0, 0x1
            return v0
            :skip_void_send
            const/4 v0, 0x0
            return v0
        """.trimIndent()
    }

    // Only mutate bytecode after all discovery and stub checks succeed.
    replaceMethodBody(
        owner = runtimeClass,
        method = getterBridge,
        registerCount = 2,
        smali = """
            check-cast p0, $dispatcherOwnerType
            invoke-virtual {p0}, $dispatcherGetterRef
            move-result-object v0
            return-object v0
        """.trimIndent(),
    )
    replaceMethodBody(
        owner = runtimeClass,
        method = dispatchBridge,
        registerCount = 8,
        smali = dispatchSmali,
    )
    // Only reads p0 (zero scratch registers required).
    startInputMethod.addInstructions(
        0,
        "invoke-static {p0}, $KEYBOARD_RUNTIME->registerModeManager(Ljava/lang/Object;)V",
    )
}

private fun isStartInputViewSignature(m: Method): Boolean =
    !AccessFlags.STATIC.isSet(m.accessFlags) &&
        m.returnType == "Z" &&
        m.parameterTypes.size == 5 &&
        m.parameterTypes[1].toString() == "Landroid/view/inputmethod/EditorInfo;" &&
        m.parameterTypes[2].toString() == "Z" &&
        m.parameterTypes[3].toString() == "Ljava/util/Map;"

private fun discoverRamblerDispatchTypes(): RamblerDispatchTypes {
    val voiceImeUtilsDef = classDefByOrNull { it.containsStringLiteral(VOICE_IME_UTILS_MARKER) }
        ?: error("VoiceImeUtils not found")
    val voiceImeUtilsClass = mutableClassDefBy(voiceImeUtilsDef)
    val clinit = voiceImeUtilsClass.methods.firstOrNull { it.name == "<clinit>" }
        ?: error("VoiceImeUtils.<clinit> not found")
    val clinitInsns = clinit.implementation?.instructions?.toList()
        ?: error("VoiceImeUtils.<clinit> has no implementation")

    val launchConstIdx = clinitInsns.indexOfFirst {
        (it as? NarrowLiteralInstruction)?.narrowLiteral == LAUNCH_JETSON_IME_KEYCODE
    }
    check(launchConstIdx >= 0) {
        "LAUNCH_JETSON_IME ($LAUNCH_JETSON_IME_KEYCODE) not found in ${voiceImeUtilsClass.type}.<clinit>"
    }

    val keyDataNewIdx = (launchConstIdx - 1 downTo maxOf(0, launchConstIdx - 4)).firstOrNull {
        clinitInsns[it].opcode == Opcode.NEW_INSTANCE
    } ?: error("KeyData NEW_INSTANCE not found in ${voiceImeUtilsClass.type}.<clinit>")
    val keyDataType = ((clinitInsns[keyDataNewIdx] as ReferenceInstruction).reference as TypeReference).type

    val keyDataCtorRef = (launchConstIdx + 1 until minOf(clinitInsns.size, launchConstIdx + 10))
        .firstNotNullOfOrNull { idx ->
            val ref = clinitInsns[idx].methodRefOrNull()
            if (clinitInsns[idx].opcode == Opcode.INVOKE_DIRECT &&
                ref != null &&
                ref.definingClass == keyDataType &&
                ref.name == "<init>" &&
                ref.parameterTypes.size == 4
            ) {
                ref.toString()
            } else {
                null
            }
        } ?: error("KeyData 4-arg <init> not found in ${voiceImeUtilsClass.type}.<clinit>")

    val sentinelFields = clinitInsns.mapNotNull { it.fieldRefOrNull() }.filter {
        it.definingClass == voiceImeUtilsClass.type && it.type == "Ljava/lang/Object;"
    }.distinct()
    check(sentinelFields.size == 1) {
        "Expected single Object sentinel field on ${voiceImeUtilsClass.type}, found ${sentinelFields.size}"
    }
    val sentinelFieldRef = sentinelFields.single().toString()

    val chipConsumerDef = classDefByOrNull { it.containsStringLiteral(UNDO_CHIP_MARKER) }
        ?: error("Undo chip consumer not found")
    val chipConsumerClass = mutableClassDefBy(chipConsumerDef)
    val acceptMethod = chipConsumerClass.methods.firstOrNull { it.containsStringLiteral(UNDO_CHIP_MARKER) }
        ?: error("Undo chip accept method not found")
    val acceptInsns = acceptMethod.implementation?.instructions?.toList()
        ?: error("Undo chip accept method has no implementation")

    val eventFactoryRef = acceptInsns.firstNotNullOfOrNull { insn ->
        val ref = insn.methodRefOrNull()
        if (insn.opcode == Opcode.INVOKE_STATIC &&
            ref != null &&
            ref.parameterTypes.map { p -> p.toString() } == listOf(keyDataType) &&
            ref.returnType != "V"
        ) {
            ref
        } else {
            null
        }
    } ?: error("Event factory (KeyData)->Event not found")
    val eventType = eventFactoryRef.returnType

    val (dispatcherSendRef, dispatcherSendIsInterface) = acceptInsns.firstNotNullOfOrNull { insn ->
        val ref = insn.methodRefOrNull()
        val isIface = insn.opcode == Opcode.INVOKE_INTERFACE
        val isVirt = insn.opcode == Opcode.INVOKE_VIRTUAL
        if ((isIface || isVirt) &&
            ref != null &&
            ref.parameterTypes.map { p -> p.toString() } == listOf(eventType) &&
            ref.returnType == "V"
        ) {
            ref to isIface
        } else {
            null
        }
    } ?: error("Dispatcher send (Event)->V not found")
    val dispatcherType = dispatcherSendRef.definingClass

    val eventClass = mutableClassDefBy(eventType)
    val objectFields = eventClass.instanceFields.filter { it.type == "Ljava/lang/Object;" }
    check(objectFields.size == 1) {
        "Expected single Object source field on $eventType, found ${objectFields.size}"
    }
    val eventSourceFieldRef = "$eventType->${objectFields.single().name}:Ljava/lang/Object;"

    val consumerInfo = runCatching {
        discoverExtensionConsumer(dispatcherType, dispatcherSendRef.name, eventType)
    }.getOrNull()

    return RamblerDispatchTypes(
        keyDataType = keyDataType,
        keyDataCtorRef = keyDataCtorRef,
        eventFactoryRef = eventFactoryRef.toString(),
        eventSourceFieldRef = eventSourceFieldRef,
        sentinelFieldRef = sentinelFieldRef,
        dispatcherType = dispatcherType,
        dispatcherSendRef = dispatcherSendRef.toString(),
        dispatcherSendIsInterface = dispatcherSendIsInterface,
        delegateFieldRef = consumerInfo?.first,
        delegateImplType = consumerInfo?.second,
        consumeEventRef = consumerInfo?.third,
    )
}

private fun discoverExtensionConsumer(
    dispatcherType: String,
    sendMethodName: String,
    eventType: String,
): Triple<String, String, String>? {
    val dispatcherClass = mutableClassDefByOrNull(dispatcherType) ?: return null
    val sendMethod = dispatcherClass.methods.firstOrNull { m ->
        !AccessFlags.STATIC.isSet(m.accessFlags) &&
            m.name == sendMethodName &&
            m.returnType == "V" &&
            m.parameterTypes.map { p -> p.toString() } == listOf(eventType)
    } ?: return null
    val sendInsns = sendMethod.implementation?.instructions?.toList() ?: return null

    val delegateField = sendInsns.firstNotNullOfOrNull { insn ->
        val ref = insn.fieldRefOrNull()
        if (insn.opcode == Opcode.IGET_OBJECT &&
            ref != null &&
            ref.definingClass == dispatcherType &&
            ref.type.startsWith("L")
        ) {
            ref
        } else {
            null
        }
    } ?: return null

    val delegateMethodName = sendInsns.firstNotNullOfOrNull { insn ->
        val ref = insn.methodRefOrNull()
        if ((insn.opcode == Opcode.INVOKE_INTERFACE || insn.opcode == Opcode.INVOKE_VIRTUAL) &&
            ref != null &&
            ref.definingClass == delegateField.type &&
            ref.returnType == "V" &&
            ref.parameterTypes.map { p -> p.toString() } == listOf(eventType)
        ) {
            ref.name
        } else {
            null
        }
    } ?: return null

    val implDef = classDefByOrNull { cls ->
        !AccessFlags.INTERFACE.isSet(cls.accessFlags) &&
            (cls.type == delegateField.type || cls.interfaces.contains(delegateField.type)) &&
            cls.methods.any { m ->
                !AccessFlags.STATIC.isSet(m.accessFlags) &&
                    !AccessFlags.ABSTRACT.isSet(m.accessFlags) &&
                    m.name == delegateMethodName &&
                    m.returnType == "V" &&
                    m.parameterTypes.map { p -> p.toString() } == listOf(eventType) &&
                    m.implementation?.instructions?.any { insn ->
                        val ref = insn.methodRefOrNull()
                        insn.opcode == Opcode.INVOKE_VIRTUAL &&
                            ref != null &&
                            ref.definingClass == cls.type &&
                            ref.returnType == "Z" &&
                            ref.parameterTypes.map { p -> p.toString() } == listOf(eventType)
                    } == true
            }
    } ?: return null
    val implSend = implDef.methods.firstOrNull { m ->
        !AccessFlags.STATIC.isSet(m.accessFlags) &&
            !AccessFlags.ABSTRACT.isSet(m.accessFlags) &&
            m.name == delegateMethodName &&
            m.returnType == "V" &&
            m.parameterTypes.map { p -> p.toString() } == listOf(eventType)
    } ?: return null
    val implSendInsns = implSend.implementation?.instructions?.toList() ?: return null

    val consumeRef = implSendInsns.firstNotNullOfOrNull { insn ->
        val ref = insn.methodRefOrNull()
        if (insn.opcode == Opcode.INVOKE_VIRTUAL &&
            ref != null &&
            ref.definingClass == implDef.type &&
            ref.returnType == "Z" &&
            ref.parameterTypes.map { p -> p.toString() } == listOf(eventType)
        ) {
            ref.toString()
        } else {
            null
        }
    } ?: return null

    return Triple(delegateField.toString(), implDef.type, consumeRef)
}

private fun findDispatcherGetter(
    startClass: MutableClass,
    dispatcherType: String,
): Pair<String, String> {
    var curType: String? = startClass.type
    val visited = mutableSetOf<String>()
    while (curType != null && visited.add(curType)) {
        val curClass = mutableClassDefByOrNull(curType) ?: break
        val getter = curClass.methods.firstOrNull { m ->
            !AccessFlags.STATIC.isSet(m.accessFlags) &&
                m.returnType == dispatcherType &&
                m.parameterTypes.isEmpty()
        }
        if (getter != null) {
            return curType to "$curType->${getter.name}()$dispatcherType"
        }
        curType = curClass.superclass
    }
    error("$dispatcherType getter not found on ${startClass.type} hierarchy")
}

private fun replaceMethodBody(
    owner: MutableClass,
    method: MutableMethod,
    registerCount: Int,
    smali: String,
) {
    val replacement = MutableMethod(
        ImmutableMethod(
            method.definingClass,
            method.name,
            method.parameters,
            method.returnType,
            method.accessFlags,
            method.annotations,
            method.hiddenApiRestrictions,
            MutableMethodImplementation(registerCount),
        ),
    )
    replacement.addInstructions(0, smali)
    val targetSet = when {
        owner.directMethods.contains(method) -> owner.directMethods
        owner.virtualMethods.contains(method) -> owner.virtualMethods
        else -> error("Method ${method.definingClass}->${method.name} not found on ${owner.type}")
    }
    targetSet.remove(method)
    targetSet.add(replacement)
}

private fun Instruction.stringLiteralOrNull(): String? =
    if (opcode == Opcode.CONST_STRING || opcode == Opcode.CONST_STRING_JUMBO) {
        ((this as? ReferenceInstruction)?.reference as? StringReference)?.string
    } else {
        null
    }

private fun Instruction.methodRefOrNull(): MethodReference? =
    (this as? ReferenceInstruction)?.reference as? MethodReference

private fun Instruction.fieldRefOrNull(): FieldReference? =
    (this as? ReferenceInstruction)?.reference as? FieldReference

private fun Method.containsStringLiteral(value: String): Boolean =
    implementation?.instructions?.any { it.stringLiteralOrNull() == value } == true

private fun ClassDef.containsStringLiteral(value: String): Boolean =
    methods.any { it.containsStringLiteral(value) }
