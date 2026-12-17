package com.wangzan101.mika.core.live

import com.wangzan101.mika.core.live.TargetGuard.EditAction
import com.wangzan101.mika.core.live.TargetGuard.EditDenial
import com.wangzan101.mika.core.live.TargetGuard.EditVerdict
import org.junit.Assert.*
import org.junit.Test

class TargetGuardTest {

    @Test fun anyNamedPackageIsNavigable() {
        for (pkg in listOf(
            "com.example.app",
            "com.android.permissioncontroller",
            "com.google.android.packageinstaller",
            TargetGuard.SYSTEM_UI_PACKAGE,
        )) {
            for (type in listOf(TargetGuard.TYPE_APPLICATION, TargetGuard.TYPE_SYSTEM,
                TargetGuard.TYPE_INPUT_METHOD, TargetGuard.TYPE_ACCESSIBILITY_OVERLAY, 0, 99)) {
                assertTrue("$pkg type=$type", TargetGuard.navigationAllowed(pkg, type))
            }
        }
    }

    @Test fun missingPackageIsNeverTrusted() {
        assertFalse(TargetGuard.navigationAllowed(null, TargetGuard.TYPE_APPLICATION))
        assertFalse(TargetGuard.navigationAllowed("", TargetGuard.TYPE_APPLICATION))
        assertFalse(TargetGuard.navigationAllowed("  ", TargetGuard.TYPE_APPLICATION))
    }

    @Test fun passwordFieldsAreEditable() {
        for (inputType in listOf(0x81, 0x91, 0xe1, 0x12, 0x01)) {
            assertEquals(EditVerdict.Allowed,
                TargetGuard.validateEdit(EditAction.SET_TEXT, inputType, text = "secret", isPassword = true))
        }
        assertTrue(TargetGuard.editAllowed(EditAction.SELECT_ALL, 0x81, isPassword = true))
    }

    @Test fun clipboardActionsAreAllowed() {
        for (action in listOf(EditAction.CUT, EditAction.COPY, EditAction.PASTE)) {
            assertEquals(EditVerdict.Allowed,
                TargetGuard.validateEdit(action, 0x01, text = "x", selectionStart = 0, selectionEnd = 1))
        }
    }

    @Test fun editTextIsCappedAt8192() {
        assertEquals(EditVerdict.Allowed, TargetGuard.validateEdit(
            EditAction.SET_TEXT, 0x01, text = "a".repeat(TargetGuard.MAX_EDIT_TEXT_LENGTH)))
        assertEquals(
            EditVerdict.Denied(EditDenial.TEXT_TOO_LONG),
            TargetGuard.validateEdit(
                EditAction.INSERT_TEXT, 0x01, text = "a".repeat(TargetGuard.MAX_EDIT_TEXT_LENGTH + 1)),
        )
        assertEquals(
            EditVerdict.Denied(EditDenial.MISSING_TEXT),
            TargetGuard.validateEdit(EditAction.SET_TEXT, 0x01),
        )
        assertEquals(EditVerdict.Allowed,
            TargetGuard.validateEdit(EditAction.SET_TEXT, 0x01, text = ""))
    }

    @Test fun requireSelectionDemandsANonEmptySelection() {
        assertEquals(
            EditVerdict.Denied(EditDenial.SELECTION_REQUIRED),
            TargetGuard.validateEdit(EditAction.INSERT_TEXT, 0x01, text = "x", requireSelection = true),
        )
        assertEquals(EditVerdict.Allowed, TargetGuard.validateEdit(
            EditAction.INSERT_TEXT, 0x01, text = "x",
            selectionStart = 2, selectionEnd = 5, requireSelection = true))
        assertEquals(
            EditVerdict.Denied(EditDenial.SELECTION_REQUIRED),
            TargetGuard.validateEdit(EditAction.DELETE_SELECTION, 0x01),
        )
        assertEquals(EditVerdict.Allowed, TargetGuard.validateEdit(
            EditAction.DELETE_SELECTION, 0x01, selectionStart = 0, selectionEnd = 3))
    }

    @Test fun malformedSelectionsAreDenied() {
        for ((start, end) in listOf(-1 to 3, 3 to 2, 0 to 11)) {
            assertEquals(
                "selection=$start..$end",
                EditVerdict.Denied(EditDenial.INVALID_SELECTION),
                TargetGuard.validateEdit(
                    EditAction.INSERT_TEXT, 0x01, text = "x",
                    selectionStart = start, selectionEnd = end, currentTextLength = 10),
            )
        }
    }

    @Test fun enterAlwaysAllowed() {
        for (action in listOf(
            TargetGuard.IME_ACTION_UNSPECIFIED, TargetGuard.IME_ACTION_NONE,
            TargetGuard.IME_ACTION_GO, TargetGuard.IME_ACTION_SEARCH,
            TargetGuard.IME_ACTION_SEND, TargetGuard.IME_ACTION_DONE,
            TargetGuard.IME_ACTION_NEXT, TargetGuard.IME_ACTION_PREVIOUS,
            TargetGuard.IME_ACTION_NEXT or TargetGuard.IME_FLAG_NO_ENTER_ACTION,
        )) {
            assertTrue("action=$action", TargetGuard.enterAllowed(action))
        }
    }
}
