package com.perch.cam.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.perch.cam.away.CloudSession
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.PhoneRole
import com.perch.cam.data.ViewerAlerts
import com.perch.cam.push.PushAlerts
import com.perch.cam.push.PushPolicy
import com.perch.cam.push.PushRefresh
import kotlinx.coroutines.launch

@Composable
fun PushOptions() {
    if (!PushAlerts.configured) return
    val context = LocalContext.current.applicationContext
    val account = remember(context) { runCatching { CloudSession.get(context) }.getOrNull() } ?: return
    val login by account.login.collectAsState()
    val accountBusy by account.busy.collectAsState()
    val settings by remember(context) { PerchPreferences(context).settingsFlow }.collectAsState()
    val role = settings.role
    if (role == PhoneRole.UNSET) return
    val store = remember(context) { PushAlerts.prefs(context) }
    var consent by remember(store) { mutableStateOf(store.getString(PushAlerts.ROLE, null)) }
    DisposableEffect(store) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, _ ->
            consent = prefs.getString(PushAlerts.ROLE, null)
        }
        store.registerOnSharedPreferenceChangeListener(listener)
        onDispose { store.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    var previous by remember(role) { mutableStateOf(settings.viewerAlerts) }
    LaunchedEffect(role, settings.viewerAlerts) {
        if (PushPolicy.renew(previous, settings.viewerAlerts, role, consent, login != null)) {
            PushRefresh.changed(context)
        }
        previous = settings.viewerAlerts
    }
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var error by remember(login, role) { mutableStateOf<String?>(null) }
    val viewer = role == PhoneRole.VIEWER
    val filtered = viewer && settings.viewerAlerts != ViewerAlerts.ALL
    val turnOff = consent != null
    GroupTitle("Optional Push Alerts")
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Note(if (viewer) "Register this phone with Firebase to receive a general alert for this account. No pictures or camera names."
            else "Send a general alert to registered viewers on this account. The service learns when activity occurs.")
        val status = when {
            saving -> "Updating push alerts…"
            turnOff && consent != role.name -> "Paused. Turn off the previous phone role before changing push settings."
            login == null -> "Sign in on both phones with the same account."
            filtered -> "Choose People and motion to receive push alerts. A general alert cannot identify people."
            turnOff -> "Push alerts are on."
            else -> "Push alerts are off."
        }
        Note(status, Modifier.padding(vertical = 8.dp))
        error?.let { Note(it, Modifier.padding(bottom = 8.dp), danger = true) }
        QuietButton(if (turnOff) "Turn Off Push Alerts" else "Turn On Push Alerts",
            enabled = !saving && !accountBusy && (turnOff || (login != null && !filtered))) {
            saving = true
            error = null
            scope.launch {
                try {
                    if (turnOff) {
                        if (!PushAlerts.disable(context)) error = "Could not confirm removal. Check your connection."
                    } else if (!PushAlerts.enable(context, role)) {
                        error = "Could not enable push alerts. Check sign-in, Google Play services and the connection."
                    }
                } finally {
                    consent = store.getString(PushAlerts.ROLE, null)
                    saving = false
                }
            }
        }
    }
}
