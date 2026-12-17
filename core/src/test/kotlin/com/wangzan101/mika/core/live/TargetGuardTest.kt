package com.wangzan101.mika.core.live

import com.wangzan101.mika.core.live.TargetGuard.EditAction
import com.wangzan101.mika.core.live.TargetGuard.EditDenial
import com.wangzan101.mika.core.live.TargetGuard.EditVerdict
import org.junit.Assert.*
import org.junit.Test

class TargetGuardTest {

    @Test fun applicationWindowsAreNavigable() {
        assertTrue(TargetGuard.navigationAllowed("com.example.app", TargetGuard.TYPE_APPLICATION))
    }

    @Test fun permissionAndInstallerPackagesAreDenied() {
        for (pkg in listOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
        )) {
            assertFalse(pkg, TargetGuard.navigationAllowed(pkg, TargetGuard.TYPE_APPLICATION))
            // A panel-looking view id does not rescue a denied package.
            assertFalse(pkg, TargetGuard.navigationAllowed(
                pkg, TargetGuard.TYPE_SYSTEM, "com.android.systemui:id/notification_stack_scroller"))
        }
    }

    @Test fun nonApplicationWindowsAreDenied() {
        for (type in listOf(
            TargetGuard.TYPE_INPUT_METHOD,
            TargetGuard.TYPE_SYSTEM,
            TargetGuard.TYPE_ACCESSIBILITY_OVERLAY,
            TargetGuard.TYPE_SPLIT_SCREEN_DIVIDER,
            TargetGuard.TYPE_MAGNIFICATION_OVERLAY,
            0, -1, 99,
        )) {
            assertFalse("type=$type", TargetGuard.navigationAllowed("com.example.app", type))
        }
    }

    @Test fun missingPackageIsNeverTrusted() {
        assertFalse(TargetGuard.navigationAllowed(null, TargetGuard.TYPE_APPLICATION))
        assertFalse(TargetGuard.navigationAllowed("", TargetGuard.TYPE_APPLICATION))
        assertFalse(TargetGuard.navigationAllowed("  ", TargetGuard.TYPE_APPLICATION))
    }

    @Test fun systemUiOnlyThroughPanelViewIds() {
        val systemUi = TargetGuard.SYSTEM_UI_PACKAGE
        for (id in TargetGuard.SYSTEM_UI_PANEL_VIEW_IDS) {
            assertTrue(id, TargetGuard.navigationAllowed(systemUi, TargetGuard.TYPE_SYSTEM, id))
        }
        // No view id, an unknown id, or a bare id without the package prefix: denied,
        // whatever the window type claims to be.
        assertFalse(TargetGuard.navigationAllowed(systemUi, TargetGuard.TYPE_SYSTEM))
        assertFalse(TargetGuard.navigationAllowed(systemUi, TargetGuard.TYPE_APPLICATION))
        assertFalse(TargetGuard.navigationAllowed(
            systemUi, TargetGuard.TYPE_SYSTEM, "com.android.systemui:id/status_bar"))
        assertFalse(TargetGuard.navigationAllowed(
            systemUi, TargetGuard.TYPE_SYSTEM, "notification_stack_scroller"))
        assertFalse(TargetGuard.navigationAllowed(
            systemUi, TargetGuard.TYPE_SYSTEM, "com.example.app:id/notification_stack_scroller"))
        // Panel id with any window type other than TYPE_SYSTEM: denied.
        for (id in TargetGuard.SYSTEM_UI_PANEL_VIEW_IDS) {
            for (type in listOf(TargetGuard.TYPE_APPLICATION, TargetGuard.TYPE_INPUT_METHOD,
                TargetGuard.TYPE_ACCESSIBILITY_OVERLAY, 0, 99)) {
                assertFalse("$id type=$type",
                    TargetGuard.navigationAllowed(systemUi, type, id))
            }
        }
    }

    @Test fun isPasswordFlagIsFailClosedSensitive() {
        // inputType looks ordinary but the node says password: sensitive.
        assertTrue(TargetGuard.sensitive(0x01, isPassword = true))
        assertTrue(TargetGuard.sensitive(0x00, isPassword = true))
        assertFalse(TargetGuard.sensitive(0x01, isPassword = false))
        assertEquals(
            EditVerdict.Denied(EditDenial.SENSITIVE_FIELD),
            TargetGuard.validateEdit(EditAction.SET_TEXT, 0x01, text = "x", isPassword = true),
        )
        assertFalse(TargetGuard.editAllowed(EditAction.SELECT_ALL, 0x01, isPassword = true))
        assertTrue(TargetGuard.editAllowed(EditAction.SELECT_ALL, 0x01, isPassword = false))
    }

    @Test fun passwordVariationsAreSensitive() {
        for (inputType in listOf(0x81, 0x91, 0xe1, 0x12)) {
            assertTrue("inputType=$inputType", TargetGuard.sensitive(inputType))
        }
        // Flags above class+variation do not hide a password field.
        assertTrue(TargetGuard.sensitive(0x81 or 0x00080000)) // NO_SUGGESTIONS
        assertTrue(TargetGuard.sensitive(0x12 or 0x00002000)) // number flag
    }

    @Test fun ordinaryFieldsAreNotSensitive() {
        // Plain text, email, URI, plain number, phone, datetime, no input type.
        for (inputType in listOf(0x01, 0x21, 0x11, 0x02, 0x03, 0x04, 0x00)) {
            assertFalse("inputType=$inputType", TargetGuard.sensitive(inputType))
        }
    }

    @Test fun editsOnPasswordFieldsAreDenied() {
        for (inputType in listOf(0x81, 0x91, 0xe1, 0x12)) {
            assertEquals(
                EditVerdict.Denied(EditDenial.SENSITIVE_FIELD),
                TargetGuard.validateEdit(EditAction.SET_TEXT, inputType, text = "secret"),
            )
        }
        assertFalse(TargetGuard.editAllowed(EditAction.SELECT_ALL, 0x81))
    }

    @Test fun clipboardActionsAreAlwaysDenied() {
        for (action in listOf(EditAction.CUT, EditAction.COPY, EditAction.PASTE)) {
            assertEquals(
                EditVerdict.Denied(EditDenial.CLIPBOARD_FORBIDDEN),
                TargetGuard.validateEdit(
                    action, 0x01, text = "x", selectionStart = 0, selectionEnd = 1),
            )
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
        // Empty text is a real edit (clearing), not missing text.
        assertEquals(EditVerdict.Allowed,
            TargetGuard.validateEdit(EditAction.SET_TEXT, 0x01, text = ""))
    }

    @Test fun requireSelectionDemandsANonEmptySelection() {
        assertEquals(
            EditVerdict.Denied(EditDenial.SELECTION_REQUIRED),
            TargetGuard.validateEdit(EditAction.INSERT_TEXT, 0x01, text = "x", requireSelection = true),
        )
        // A collapsed cursor is not a selection.
        assertEquals(
            EditVerdict.Denied(EditDenial.SELECTION_REQUIRED),
            TargetGuard.validateEdit(
                EditAction.INSERT_TEXT, 0x01, text = "x",
                selectionStart = 2, selectionEnd = 2, requireSelection = true),
        )
        assertEquals(EditVerdict.Allowed, TargetGuard.validateEdit(
            EditAction.INSERT_TEXT, 0x01, text = "x",
            selectionStart = 2, selectionEnd = 5, requireSelection = true))
        // Deleting a selection implies require_selection even when not asked.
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

    @Test fun enterOnlyForNextAndPrevious() {
        assertTrue(TargetGuard.enterAllowed(TargetGuard.IME_ACTION_NEXT))
        assertTrue(TargetGuard.enterAllowed(TargetGuard.IME_ACTION_PREVIOUS))
        for (action in listOf(
            TargetGuard.IME_ACTION_UNSPECIFIED,
            TargetGuard.IME_ACTION_NONE,
            TargetGuard.IME_ACTION_GO,
            TargetGuard.IME_ACTION_SEARCH,
            TargetGuard.IME_ACTION_SEND,
            TargetGuard.IME_ACTION_DONE,
        )) {
            assertFalse("action=$action", TargetGuard.enterAllowed(action))
        }
        // Unrelated ime flags do not change the action.
        assertTrue(TargetGuard.enterAllowed(TargetGuard.IME_ACTION_NEXT or 0x08000000))
    }

    @Test fun noEnterActionFlagAlwaysWins() {
        // Strict divergence from Joyride: the flag beats even NEXT/PREVIOUS.
        assertFalse(TargetGuard.enterAllowed(
            TargetGuard.IME_ACTION_NEXT or TargetGuard.IME_FLAG_NO_ENTER_ACTION))
        assertFalse(TargetGuard.enterAllowed(
            TargetGuard.IME_ACTION_PREVIOUS or TargetGuard.IME_FLAG_NO_ENTER_ACTION))
    }
}
