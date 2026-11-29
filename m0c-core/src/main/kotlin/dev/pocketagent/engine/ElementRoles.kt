package dev.pocketagent.engine

import dev.pocketagent.contracts.ElementRole

/**
 * The one class-name → [ElementRole] mapping the device layer uses.
 *
 * CAP-2: the collector's role is what the gate reads when it decides whether an editor action has a target
 * (`editor_action_requires_editable_target`), and what the model reads when it chooses a field to type into. The
 * class-name check alone missed the fields real apps use: Messages' recipient box is an
 * `MultiAutoCompleteTextView`, Chrome's URL bar variants are `AutoCompleteTextView`s, and a plain `TextView`
 * configured with `ACTION_SET_TEXT` is editable too. `isEditable` is the platform's own answer to "does this
 * accept text", so it wins over the class name; the class names stay for a node that reports the flag late
 * (a disabled editor during a layout pass is still an editor).
 *
 * Pure on purpose: the device layer holds an `AccessibilityNodeInfo`, which is not testable on the JVM, while
 * this rule is the thing that must not drift.
 */
object ElementRoles {

    /**
     * @param className the platform's class name (`android.widget.MultiAutoCompleteTextView`), possibly null.
     * @param editable the platform's `isEditable`, i.e. "accepts ACTION_SET_TEXT" — see the doc above.
     */
    fun of(className: String?, editable: Boolean): ElementRole {
        val cls = className.orEmpty()
        return when {
            // The platform's own answer first: a node that accepts ACTION_SET_TEXT is a field whatever it is
            // called. `isEditable` is true for every EditText subclass (AutoComplete/MultiAutoComplete included)
            // and for a TextView an app configured as one.
            editable -> ElementRole.EDIT_TEXT
            // A controller that reports the flag late (disabled during a layout pass) is still a text field by class.
            cls.contains("AutoCompleteTextView") -> ElementRole.EDIT_TEXT
            cls.contains("EditText") -> ElementRole.EDIT_TEXT
            cls.contains("Button") -> ElementRole.BUTTON
            cls.contains("TextView") -> ElementRole.TEXT
            cls.contains("ImageView") -> ElementRole.IMAGE
            cls.contains("CheckBox") || cls.contains("Switch") -> ElementRole.CHECKBOX
            else -> ElementRole.OTHER
        }
    }
}
