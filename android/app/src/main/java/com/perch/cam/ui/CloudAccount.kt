package com.perch.cam.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.perch.cam.away.AccountConfig
import com.perch.cam.away.CloudSession

/** No account settings or SDK initialization in private builds. */
@Composable
fun CloudAccount() {
    if (AccountConfig.configured == null) return
    val activity = LocalContext.current as? ComponentActivity ?: return
    val account = remember(activity) { runCatching { CloudSession.get(activity) }.getOrNull() }
    GroupTitle("Cloud Account")
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        if (account == null) {
            Note("Secure account storage is unavailable on this phone.", danger = true)
            return@Column
        }
        val session by account.login.collectAsState()
        val busy by account.busy.collectAsState()
        val notice by account.notice.collectAsState()
        Note(if (session == null) "Sign in on both phones with the same account to connect away from home."
             else "Signed in. Only phones using the same account can meet through this service.")
        Note(account.config.service, Modifier.padding(vertical = 8.dp))
        notice?.let { Note(it, Modifier.padding(bottom = 8.dp), danger = true) }
        if (session == null) {
            MainButton("Sign In", enabled = !busy) { account.signIn(activity) }
        } else {
            QuietButton("Sign Out", enabled = !busy) { account.signOut(activity) }
        }
    }
}
