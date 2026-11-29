package dev.pocketagent.m0c

import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.engine.ElementRoles
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * CAP-2: the fields Messages and Chrome actually use are editors.
 *
 * 20261129-095514 (msg01, 3/3 FAIL): Messages' recipient box was collected as role `text`, so the gate refused
 * the approved Enter with `editor_action_requires_editable_target`, and the model's observation said "text" where
 * a person would see an input field. The class was `android.widget.MultiAutoCompleteTextView` and the node
 * reported `isEditable`; both were ignored by the old class-name check.
 */
class ElementRolesTest {

    @Test
    fun anEditableMultiAutoCompleteFieldIsAnEditor() {
        assertEquals(
            ElementRole.EDIT_TEXT,
            ElementRoles.of("android.widget.MultiAutoCompleteTextView", editable = true),
        )
    }

    @Test
    fun anEditableAutoCompleteFieldIsAnEditor() {
        assertEquals(
            ElementRole.EDIT_TEXT,
            ElementRoles.of("android.widget.AutoCompleteTextView", editable = true),
        )
    }

    @Test
    fun anyNodeThatAcceptsSetTextIsAnEditor() {
        // A TextView with ACTION_SET_TEXT is a field, whatever its class says.
        assertEquals(ElementRole.EDIT_TEXT, ElementRoles.of("android.widget.TextView", editable = true))
        assertEquals(ElementRole.EDIT_TEXT, ElementRoles.of("android.view.View", editable = true))
        assertEquals(ElementRole.EDIT_TEXT, ElementRoles.of(null, editable = true))
    }

    @Test
    fun anEditTextIsAnEditorEvenWhenTheFlagIsLate() {
        // A disabled editor during a layout pass reports editable=false; its class is still an editor.
        assertEquals(ElementRole.EDIT_TEXT, ElementRoles.of("android.widget.EditText", editable = false))
    }

    @Test
    fun aPlainTextViewStaysText() {
        assertEquals(ElementRole.TEXT, ElementRoles.of("android.widget.TextView", editable = false))
        assertEquals(ElementRole.TEXT, ElementRoles.of("android.widget.TextView", editable = false))
    }

    @Test
    fun theOtherRolesKeepTheirClassRules() {
        assertEquals(ElementRole.BUTTON, ElementRoles.of("android.widget.Button", false))
        assertEquals(ElementRole.IMAGE, ElementRoles.of("android.widget.ImageView", false))
        assertEquals(ElementRole.CHECKBOX, ElementRoles.of("android.widget.CheckBox", false))
        assertEquals(ElementRole.CHECKBOX, ElementRoles.of("android.widget.Switch", false))
        assertEquals(ElementRole.OTHER, ElementRoles.of("android.widget.FrameLayout", false))
        assertEquals(ElementRole.OTHER, ElementRoles.of(null, false))
    }
}
