package com.perch.cam.detection

import android.content.Context

/** Zero is off. A single selected bit also has to be in the regular detection mask. */
internal class DeliveryPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("perch_delivery", Context.MODE_PRIVATE)
    var zone: Int
        get() = prefs.getInt("zone", 0).takeIf { it in 1..Zones.ALL && it.countOneBits() == 1 } ?: 0
        set(value) { prefs.edit().putInt("zone", value).apply() }
}
