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

    /** Permission and install-confirmation surfaces are never navigable. */
    val DENIED_PACKAGES: Set<String> = setOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
    )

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

    /**
     * True only for an application window outside the denylist, or for a
     * SystemUI panel named by [viewIdResourceName]. Input-method, system,
     * overlay, divider and magnification windows are never navigable, and a
     * missing package is never trusted.
     */
    fun navigationAllowed(
        packageName: String?,
        windowType: Int,
        viewIdResourceName: String? = null,
    ): Boolean {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty() || pkg in DENIED_PACKAGES) return false
        if (pkg == SYSTEM_UI_PACKAGE) {
            // Panel id alone is not enough: SystemUI only as a TYPE_SYSTEM window.
            return windowType == TYPE_SYSTEM &&
                viewIdResourceName?.trim() in SYSTEM_UI_PANEL_VIEW_IDS
        }
        return windowType == TYPE_APPLICATION
    }

    // InputType class (low nibble) + variation bits; flags above them are
    // ignored so e.g. NO_SUGGESTIONS on a password field stays sensitive.
    private const val INPUT_TYPE_CLASS_AND_VARIATION_MASK = 0x00000fff

    /** Password variations: text, visible, web and numeric password. */
    val SENSITIVE_INPUT_TYPES: Set<Int> = setOf(0x81, 0x91, 0xe1, 0x12)

    /**
     * Fail-closed: [isPassword] (e.g. AccessibilityNodeInfo.isPassword, which
     * can be true when inputType hides it) OR a password inputType is sensitive.
     */
    fun sensitive(inputType: Int, isPassword: Boolean = false): Boolean =
        isPassword ||
            (inputType and INPUT_TYPE_CLASS_AND_VARIATION_MASK) in SENSITIVE_INPUT_TYPES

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
        SENSITIVE_FIELD,
        CLIPBOARD_FORBIDDEN,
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
     * Editor-safety validator. An edit is allowed only when the field is not a
     * password field, the action never touches the clipboard, any supplied
     * text fits [MAX_EDIT_TEXT_LENGTH], and the selection requirements hold:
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
        if (sensitive(inputType, isPassword)) return EditVerdict.Denied(EditDenial.SENSITIVE_FIELD)
        if (action == EditAction.CUT || action == EditAction.COPY || action == EditAction.PASTE) {
            return EditVerdict.Denied(EditDenial.CLIPBOARD_FORBIDDEN)
        }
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

    /**
     * Enter may be synthesized only to move between fields (NEXT/PREVIOUS).
     * Strict, diverging from Joyride: [IME_FLAG_NO_ENTER_ACTION] always wins,
     * even when the declared action is NEXT or PREVIOUS, and submitting
     * actions (GO/SEARCH/SEND/DONE) never count as enter.
     */
    fun enterAllowed(imeOptions: Int): Boolean {
        if (imeOptions and IME_FLAG_NO_ENTER_ACTION != 0) return false
        return when (imeOptions and IME_MASK_ACTION) {
            IME_ACTION_NEXT, IME_ACTION_PREVIOUS -> true
            else -> false
        }
    }
}
