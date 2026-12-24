package dev.autobridge.car

import androidx.annotation.StringRes
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import dev.autobridge.R

/**
 * Asks before a list is wiped or a saved entry is removed. A car app cannot show a dialog, so the confirmation is a screen of
 * its own, pushed in front of the clear; it pops itself whichever way the user answers.
 */
class CarConfirmClearScreen(
    carContext: CarContext,
    private val title: String,
    private val message: String,
    private val confirmLabel: String,
    private val onConfirm: () -> Unit
) : Screen(carContext) {

    /** Wiping a whole list: the button says "Clear". */
    constructor(
        carContext: CarContext,
        @StringRes title: Int,
        @StringRes message: Int,
        onConfirm: () -> Unit
    ) : this(
        carContext,
        carContext.getString(title),
        carContext.getString(message),
        carContext.getString(R.string.action_clear),
        onConfirm
    )

    companion object {
        /** Removing one saved entry: names it, with its address, so a mis-tap is easy to see. */
        fun remove(carContext: CarContext, name: String, address: String, onConfirm: () -> Unit) =
            CarConfirmClearScreen(
                carContext,
                carContext.getString(R.string.car_remove_confirm_title),
                carContext.getString(R.string.car_remove_confirm_message, name, address),
                carContext.getString(R.string.car_remove_confirm_action),
                onConfirm
            )
    }

    override fun onGetTemplate(): Template =
        MessageTemplate.Builder(message)
            .setTitle(title)
            .setHeaderAction(Action.BACK)
            .addAction(
                Action.Builder()
                    .setTitle(confirmLabel)
                    .setOnClickListener {
                        onConfirm()
                        screenManager.pop()
                    }
                    .build()
            )
            .addAction(
                Action.Builder()
                    .setTitle(carContext.getString(R.string.action_cancel))
                    .setOnClickListener { screenManager.pop() }
                    .build()
            )
            .build()
}
