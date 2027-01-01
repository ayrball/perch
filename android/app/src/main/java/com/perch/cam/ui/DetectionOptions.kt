package com.perch.cam.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.perch.cam.detection.DeliveryPreferences
import com.perch.cam.detection.DetectionPreferences
import com.perch.cam.detection.DetectionSettings
import com.perch.cam.detection.PowerProfile
import com.perch.cam.detection.Zones

@Composable
fun DetectionOptions() {
    val context = LocalContext.current
    val prefs = remember(context) { DetectionPreferences(context) }
    var s by remember(prefs) { mutableStateOf(prefs.read()) }
    fun save(next: DetectionSettings) {
        prefs.save(next)
        s = next
    }
    val hours = remember { (0..23).map { it to it.toString().padStart(2, '0') + ":00" } }
    val profiles = remember { PowerProfile.entries.map { it to it.label } }
    val inset = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)

    GroupTitle("Detection zones")
    Note("Tap cells to watch parts of the upright, unmirrored picture. Perch checks motion and object centres there. Video and snapshots still show the full picture.", inset)
    repeat(Zones.ROWS) { row ->
        Row(Modifier.padding(horizontal = 16.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            repeat(Zones.COLUMNS) { col ->
                val bit = 1 shl (row * Zones.COLUMNS + col)
                val on = s.zones and bit != 0
                Box(
                    Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(8.dp))
                        .background(if (on) palette.accent else palette.quiet)
                        .toggleable(on, role = Role.Checkbox) { save(s.copy(zones = s.zones xor bit)) },
                    contentAlignment = Alignment.Center
                ) {
                    Text("${'A' + row}${col + 1}" + if (on) " ✓" else "", color = if (on) palette.onAccent else palette.muted)
                }
            }
        }
    }
    if (s.zones == 0) Note("No zones selected. Detection and greetings are off.", inset, danger = true)
    ValueRow("Watch all zones", "${s.zones.countOneBits()} of ${Zones.ALL.countOneBits()}", onClick = { save(s.copy(zones = Zones.ALL)) })

    val delivery = remember(context) { DeliveryPreferences(context) }
    var deliveryZone by remember(delivery) { mutableStateOf(delivery.zone) }
    val sites = remember {
        listOf(0 to "Off") + (0 until Zones.COLUMNS * Zones.ROWS).map { i ->
            (1 shl i) to "${'A' + i / Zones.COLUMNS}${i % Zones.COLUMNS + 1}"
        }
    }
    GroupTitle("Possible delivery")
    ChoiceRow("Delivery zone", sites, deliveryZone) {
        delivery.zone = it
        deliveryZone = it
    }
    Note("Choose one watched cell above. Turn on people detection. Keep the camera still. Perch checks pictures on this phone for a new shape that stays for 20 seconds after a person leaves.", inset)
    Note("Perch cannot identify packages. Shadows or other objects can trigger alerts. Small or hidden deliveries may go unnoticed.", inset)
    if (deliveryZone != 0 && (s.zones and deliveryZone) == 0) {
        Note("Delivery alerts are paused. Turn on the selected cell above.", inset, danger = true)
    }

    GroupTitle("Greeting hours")
    SwitchRow("Limit greeting times", s.limitGreetings, "Use the greeting and delay above. The delay starts during allowed hours on this phone.") {
        save(s.copy(limitGreetings = it))
    }
    if (s.limitGreetings) {
        ChoiceRow("Start", hours, s.greetStart) { save(s.copy(greetStart = it)) }
        ChoiceRow("Stop", hours, s.greetEnd) { save(s.copy(greetEnd = it)) }
        if (s.greetStart == s.greetEnd) Note("Matching hours allow greetings all day.", inset)
    }

    GroupTitle("Camera power")
    SwitchRow("Adapt to phone heat", s.adaptive, "On Android 10 or later, moderate heat limits recording to 1080p. Severe heat selects Saver. Battery heat protection stays on.") {
        save(s.copy(adaptive = it))
    }
    Line()
    SwitchRow("Schedule power use", s.schedule, "Normal uses your recording setting. Balanced limits it to 1080p. Saver limits it to 720p and checks less often. The lowest limit applies.") {
        save(s.copy(schedule = it))
    }
    if (s.schedule) {
        ChoiceRow("Day starts", hours, s.dayStart) { save(s.copy(dayStart = it)) }
        ChoiceRow("Day power", profiles, s.day) { save(s.copy(day = it)) }
        ChoiceRow("Night starts", hours, s.nightStart) { save(s.copy(nightStart = it)) }
        ChoiceRow("Night power", profiles, s.night) { save(s.copy(night = it)) }
        Note("Times use this phone’s clock. Matching times keep day power on. A quality change starts a new clip.", inset)
    }
}
