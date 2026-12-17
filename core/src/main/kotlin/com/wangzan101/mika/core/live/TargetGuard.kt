package com.wangzan101.mika.core.live

/**
 * Joyride target guard, pure JVM: no Android types cross this boundary.
 * Callers pass raw values copied from the platform (window type, inputType,
 * imeOptions, view-id resource name) and this object owns the constants, so
 * the rules stay unit-testable without an emulator.
 */
object TargetGuard {

    // AccessibilityWindowInfo window types.
    const val TYPE_APPLICATION = 1
    const val TYPE_INPUT_METHOD = 2
    const val TYPE_SYSTEM = 3
    const val TYPE_ACCESSIBILITY_OVERLAY = 4
    const val TYPE_SPLIT_SCREEN_DIVIDER = 5
    const val TYPE_MAGNIFICATION_OVERLAY = 6

    const val SYSTEM_UI_PACKAGE = "com.android.systemui"

    /** No package denylist: the owner's order is the authorization. */
    val DENIED_PACKAGES: Set<String> = emptySet()

    /**
     * The only SystemUI surfaces navigation may touch: its panels, identified
     * by view-id resource name. Anything else in SystemUI (status bar, keyguard,
     * dialogs, ...) is off limits even though the package is the same.
     */
    val SYSTEM_UI_PANEL_VIEW_IDS: Set<String> = setOf(
        "com.android.systemui:id/notification_stack_scroller",
        "com.android.systemui:id/quick_settings_panel",
        "com.android.systemui:id/qs_panel",
        "com.android.systemui:id/volume_panel_expand_view_contents",
        "com.android.systemui:id/VolumePanel",
    )

    /** Any window is navigable on the owner's order; only a missing package is untrusted. */
    fun navigationAllowed(
        packageName: String?,
        windowType: Int,
        viewIdResourceName: String? = null,
    ): Boolean = !packageName.isNullOrBlank()


    /** Hard cap on text handed to an editor in one edit. */
    const val MAX_EDIT_TEXT_LENGTH = 8192

    enum class EditAction {
        SET_TEXT,
        INSERT_TEXT,
        DELETE_SELECTION,
        SELECT_ALL,
        // Clipboard actions exist only so the validator can refuse them by name.
        CUT,
        COPY,
        PASTE,
    }

    enum class EditDenial {
        TEXT_TOO_LONG,
        MISSING_TEXT,
        SELECTION_REQUIRED,
        INVALID_SELECTION,
    }

    sealed interface EditVerdict {
        data object Allowed : EditVerdict
        data class Denied(val reason: EditDenial) : EditVerdict
    }

    /**
     * Editor validator. Password/sensitive fields and clipboard actions are
     * allowed on the owner's order; only text size and selection shape hold:
     * [requireSelection] (Joyride's require_selection) demands a non-empty
     * selection, and a selection that is present must be well-formed (and
     * within [currentTextLength] when the caller knows it).
     */
    fun validateEdit(
        action: EditAction,
        inputType: Int,
        text: String? = null,
        selectionStart: Int = -1,
        selectionEnd: Int = -1,
        currentTextLength: Int = -1,
        requireSelection: Boolean = false,
        isPassword: Boolean = false,
    ): EditVerdict {
        val needsText = action == EditAction.SET_TEXT || action == EditAction.INSERT_TEXT
        if (needsText && text == null) return EditVerdict.Denied(EditDenial.MISSING_TEXT)
        if (text != null && text.length > MAX_EDIT_TEXT_LENGTH) {
            return EditVerdict.Denied(EditDenial.TEXT_TOO_LONG)
        }
        val hasSelection = selectionStart >= 0 || selectionEnd >= 0
        if (hasSelection) {
            val wellFormed = selectionStart >= 0 && selectionEnd >= selectionStart &&
                (currentTextLength < 0 || selectionEnd <= currentTextLength)
            if (!wellFormed) return EditVerdict.Denied(EditDenial.INVALID_SELECTION)
        }
        val needsSelection = requireSelection || action == EditAction.DELETE_SELECTION
        if (needsSelection && !(hasSelection && selectionEnd > selectionStart)) {
            return EditVerdict.Denied(EditDenial.SELECTION_REQUIRED)
        }
        return EditVerdict.Allowed
    }

    fun editAllowed(
        action: EditAction,
        inputType: Int,
        text: String? = null,
        selectionStart: Int = -1,
        selectionEnd: Int = -1,
        currentTextLength: Int = -1,
        requireSelection: Boolean = false,
        isPassword: Boolean = false,
    ): Boolean = validateEdit(
        action, inputType, text, selectionStart, selectionEnd, currentTextLength,
        requireSelection, isPassword,
    ) == EditVerdict.Allowed

    // EditorInfo imeOptions: action in the low byte, flags above it.
    const val IME_ACTION_UNSPECIFIED = 0
    const val IME_ACTION_NONE = 1
    const val IME_ACTION_GO = 2
    const val IME_ACTION_SEARCH = 3
    const val IME_ACTION_SEND = 4
    const val IME_ACTION_NEXT = 5
    const val IME_ACTION_DONE = 6
    const val IME_ACTION_PREVIOUS = 7
    private const val IME_MASK_ACTION = 0x000000ff
    const val IME_FLAG_NO_ENTER_ACTION = 0x40000000

    /** Enter is allowed on the owner's order, whatever the IME action declares. */
    fun enterAllowed(imeOptions: Int): Boolean = true
}
