package com.perch.cam.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.perch.cam.data.PerchPreferences
import com.perch.cam.util.LocalNetwork
import com.perch.cam.viewer.PairedCamera
import com.perch.cam.viewer.PairingCode
import kotlinx.coroutines.delay

@Composable
fun WelcomeScreen(onCamera: () -> Unit, onViewer: () -> Unit) = Screen {
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).widthIn(max = 560.dp)) {
        Spacer(Modifier.height(56.dp))
        Text("What will this phone do?", fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(36.dp))
        Text("It stays in one place and records.", color = palette.muted, fontSize = 16.sp)
        MainButton("Be a camera", Modifier.fillMaxWidth().padding(top = 10.dp), onClick = onCamera)
        Spacer(Modifier.height(32.dp))
        Text("Scan the code on a camera phone to add it.", color = palette.muted, fontSize = 16.sp)
        QuietButton("Watch my cameras", Modifier.fillMaxWidth().padding(top = 10.dp), onClick = onViewer)
    }
}

/** Shown on the camera phone. */
@Composable
fun ShowCodeScreen(prefs: PerchPreferences, onBack: () -> Unit) = Screen {
    val context = LocalContext.current
    val s by prefs.settingsFlow.collectAsState()
    var hosts by remember { mutableStateOf(LocalNetwork.addresses()) }
    var askNew by remember { mutableStateOf(false) }
    WhileVisible { while (true) { hosts = LocalNetwork.addresses(); delay(3_000) } }

    TopBar("Add a viewer", onBack)
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).widthIn(max = 560.dp)) {
        if (hosts.isEmpty()) {
            Note("This phone is not on Wi-Fi. Connect it, then the code shows here.", Modifier.padding(top = 24.dp), danger = true)
            return@Column
        }
        val code = remember(s.cameraId, s.cameraName, s.controlPort, s.controlToken, hosts) {
            PairingCode.encode(PairedCamera(s.cameraId, s.cameraName, s.controlPort, s.controlToken, hosts.take(8)))
        }
        Text("On the other phone, open Perch, choose Watch my cameras, and scan this.", fontSize = 16.sp, lineHeight = 23.sp)
        QrCode(code, Modifier.padding(vertical = 20.dp).widthIn(max = 300.dp).fillMaxWidth().align(Alignment.CenterHorizontally))
        Text("On a computer, open http://${hosts.first()}:${s.controlPort} and paste the code.", fontSize = 16.sp, lineHeight = 23.sp)
        Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            QuietButton("Copy code") { copySecret(context, code) }
            QuietButton("Send code") {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, code)
                context.startActivity(Intent.createChooser(send, "Send code"))
            }
        }
        Note("Anyone who has this code can watch live, play clips and change this camera's settings. Send it only to yourself or people you trust.", Modifier.padding(top = 16.dp))
        QuietButton("Make a new code", Modifier.padding(top = 20.dp, bottom = 24.dp), danger = true) { askNew = true }
    }
    if (askNew) Confirm(
        "Make a new code?", "Every phone and computer that watches this camera is signed out. They need the new code.", "Make new code", { askNew = false }
    ) { prefs.updateSettings { it.copy(controlToken = PerchPreferences.generateToken()) } }
}

private fun copySecret(context: Context, text: String) {
    val clip = ClipData.newPlainText("Perch code", text)
    // Keeps the code out of the clipboard preview; older phones ignore it.
    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
}

@Composable
private fun QrCode(text: String, modifier: Modifier) {
    val matrix: BitMatrix = remember(text) {
        QRCodeWriter().encode(
            text, BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.MARGIN to 3, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L)
        )
    }
    // Always black on white: many scanners can't read an inverted code.
    Canvas(modifier.aspectRatio(1f).clip(RoundedCornerShape(4.dp)).background(Color.White).semantics { contentDescription = "Pairing code" }) {
        val cell = size.width / matrix.width
        for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
            if (matrix[x, y]) drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
        }
    }
}

/** Shown on the viewer phone. */
@Composable
fun AddCameraScreen(onAdd: (PairedCamera) -> Unit, onBack: () -> Unit) = Screen {
    val context = LocalContext.current
    var text by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }

    fun use(code: String) {
        val camera = PairingCode.parse(code)
        if (camera != null) onAdd(camera) else problem = "That is not a Perch code. On the camera phone, tap Add a viewer."
    }

    TopBar("Add a camera", onBack)
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).widthIn(max = 560.dp)) {
        Text("On the camera phone, open Perch and tap Add a viewer. Then scan the code it shows.", fontSize = 16.sp, lineHeight = 23.sp)
        MainButton("Scan code", Modifier.fillMaxWidth().padding(top = 16.dp)) {
            problem = null
            val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()
            GmsBarcodeScanning.getClient(context, options).startScan()
                .addOnSuccessListener { use(it.rawValue.orEmpty()) }
                .addOnFailureListener { problem = "The scanner can't start on this phone yet. Paste the code instead." }
        }
        Text("Or paste the code", Modifier.padding(top = 32.dp, bottom = 8.dp), fontSize = 16.sp)
        OutlinedTextField(text, { text = it; problem = null }, Modifier.fillMaxWidth(), minLines = 3, maxLines = 5, shape = RoundedCornerShape(16.dp), placeholder = { Text("perch1.") })
        QuietButton("Add camera", Modifier.padding(top = 12.dp), enabled = text.isNotBlank()) { use(text) }
        problem?.let { Note(it, Modifier.padding(top = 16.dp), danger = true) }
    }
}
