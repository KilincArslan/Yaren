package com.agenticdroid.ui.onboarding

import com.agenticdroid.ui.YarenAvatar
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

@Composable
internal fun BrandSignature(modifier: Modifier = Modifier) {
    YarenAvatar(modifier = modifier, decorative = true)
}

@Composable
internal fun PairingStatus() {
    Text("Aile cihazı bağlı", style = MaterialTheme.typography.titleMedium)
}

@Composable
internal fun OnboardingArt(stage: () -> Float, modifier: Modifier = Modifier, waitingForPair: Boolean = false) {
    Box(modifier, contentAlignment = Alignment.Center) {
        YarenAvatar(modifier = Modifier.fillMaxHeight(), decorative = true)
    }
}
