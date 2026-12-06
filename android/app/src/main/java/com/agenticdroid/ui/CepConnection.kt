package com.agenticdroid.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.agenticdroid.SettingsUiActions
import com.agenticdroid.SettingsUiState
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

@Composable
internal fun CepConnection(settings: SettingsUiState, actions: SettingsUiActions, onDone: () -> Unit) {
    var url by remember { mutableStateOf(settings.gatewayUrl) }
    var code by remember { mutableStateOf(settings.sessionCode) }
    var advanced by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val context = LocalContext.current
    var scanning by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(if (settings.sessionCode.isBlank()) "Yaren’i kullanmak için erişim kodunu gir."
            else "Bu cihaz için bir erişim kodu kayıtlı.", style = MaterialTheme.typography.bodyLarge)
        OutlinedTextField(value = code, onValueChange = { code = it.take(500); error = "" },
            modifier = Modifier.fillMaxWidth(), label = { Text("Erişim kodu") },
            singleLine = true, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
        if (settings.sessionCode.isBlank()) TextButton(enabled = !scanning, onClick = {
            scanning = true
            val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
            GmsBarcodeScanning.getClient(context, options).startScan()
                .addOnSuccessListener { scanned ->
                    val raw = scanned.rawValue.orEmpty().trim()
                    if (raw.length in 24..128 && raw.all { it.code in 33..126 } && "://" !in raw) {
                        code = raw
                        error = ""
                    } else error = "Bu bir asistan erişim kodu değil."
                }.addOnFailureListener { error = "Kod okunamadı. Tekrar deneyebilir veya erişim kodunu girebilirsin." }
                .addOnCompleteListener { scanning = false }
        }) { Text("Erişim kodunu QR ile okut") }
        TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "Özel sunucuyu gizle" else "Özel sunucu") }
        if (advanced) {
            OutlinedTextField(value = url, onValueChange = { url = it.take(500); error = "" },
                modifier = Modifier.fillMaxWidth(), label = { Text("Sunucu adresi") },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        }
        if (error.isNotEmpty()) {
            Text(error, color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        Button(onClick = {
            if (actions.onSaveConnection(url, code)) onDone()
            else error = "Bilgiler kaydedilemedi. Erişim kodunu ve sunucu adresini kontrol edip tekrar dene."
        }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), shape = RoundedCornerShape(28.dp)) {
            Text("Kaydet")
        }
    }
}
