package com.agenticdroid

import com.agenticdroid.ui.YarenWordmark
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.credentials.*
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import com.agenticdroid.ui.onboarding.SetupSurface
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.*
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

@Composable
internal fun LoginPanel(activity: ComponentActivity, openMain: (() -> Unit)?) {
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var register by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var attempted by remember { mutableStateOf(false) }
    val emailInvalid = attempted && !android.util.Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches()
    val passwordInvalid = attempted && (password.isEmpty() || (register && password.length < 6))
    fun submit(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = ""
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: GetCredentialCancellationException) {
                // Account picker dismissed by the user.
            } catch (error: Exception) {
                message = when (error) {
                    is NoCredentialException -> "Telefonda kullanılabilir Google hesabı bulunamadı."
                    is FirebaseNetworkException -> "İnternet bağlantınızı kontrol edip tekrar deneyin."
                    is FirebaseAuthWeakPasswordException -> "Daha güçlü bir parola seçin."
                    is FirebaseAuthInvalidCredentialsException -> "Giriş bilgilerinizi kontrol edin."
                    else -> "Hesap işlemi tamamlanamadı. Bilgilerinizi kontrol edip tekrar deneyin."
                }
            } finally {
                busy = false
            }
        }
    }
    SetupSurface {
        Surface {
            Column(Modifier.fillMaxWidth().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState())
                .padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                YarenWordmark { Text("Yaren", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
                Spacer(Modifier.height(24.dp))
                Text(if (register) "Hesap oluştur" else "Giriş yap", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text(if (register) "Başlamak için hesabını oluştur." else "Devam etmek için hesabına giriş yap.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (openMain != null) {
                    Button(onClick = openMain) { Text("Giriş ekranını aç") }
                    return@Column
                }
                OutlinedTextField(email, { email = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !busy, isError = emailInvalid, supportingText = { if (emailInvalid) Text("Geçerli bir e-posta adresi gir.") },
                    label = { Text("E-posta") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
                OutlinedTextField(password, { password = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !busy, isError = passwordInvalid, supportingText = { if (passwordInvalid) Text(if (register) "En az 6 karakterli bir parola gir." else "Parolanı gir.") },
                    label = { Text("Parola") }, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                Button(modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), shape = RoundedCornerShape(28.dp), enabled = !busy, onClick = {
                    attempted = true
                    if (!android.util.Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches() || password.isEmpty() || (register && password.length < 6)) return@Button
                    submit {
                        val auth = FirebaseAuth.getInstance()
                        if (register) auth.createUserWithEmailAndPassword(email.trim(), password).await()
                        else auth.signInWithEmailAndPassword(email.trim(), password).await()
                    }
                }) { Text(if (register) "Hesap oluştur" else "Giriş yap") }
                OutlinedButton(modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), shape = RoundedCornerShape(28.dp), enabled = !busy, onClick = {
                    submit {
                        val option = GetSignInWithGoogleOption.Builder(activity.getString(R.string.default_web_client_id)).build()
                        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
                        val result = CredentialManager.create(activity).getCredential(activity, request).credential
                        require(result is CustomCredential && result.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL)
                        val token = GoogleIdTokenCredential.createFrom(result.data).idToken
                        FirebaseAuth.getInstance().signInWithCredential(GoogleAuthProvider.getCredential(token, null)).await()
                    }
                }) { Text("Google ile devam et") }
                TextButton(enabled = !busy, onClick = { register = !register; password = ""; message = ""; attempted = false }) {
                    Text(if (register) "Mevcut hesabımla giriş yap" else "E-posta ile hesap oluştur")
                }
                if (busy) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("İşlem sürüyor…") }
                if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
    }
}

private class ProfileAttempt {
    var failed by mutableStateOf(false)
    var running by mutableStateOf(false)
    var completed by mutableStateOf(false)
    var attempt by mutableIntStateOf(0)
}
private val profileAttempts = mutableMapOf<String, ProfileAttempt>()
private fun profileAttempt(uid: String) = profileAttempts.getOrPut(uid) { ProfileAttempt() }

@Composable
internal fun AccountProfileEffect(uid: String) {
    val state = remember(uid) { profileAttempt(uid) }
    LaunchedEffect(uid, state.attempt) {
        if (state.running || state.completed || state.failed) return@LaunchedEffect
        state.running = true
        try {
            val db = FirebaseFirestore.getInstance()
            val profile = db.collection("users").document(uid)
            db.runTransaction { tx ->
                if (!tx.get(profile).exists()) tx.set(profile, mapOf("createdAt" to FieldValue.serverTimestamp()))
                Unit
            }.await()
            state.completed = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            state.failed = true
        } finally {
            state.running = false
        }
    }
}

private val addressNamePattern = Regex("""[\p{L}\p{M}'’ -]{1,40}""")

internal fun addressName(context: android.content.Context, user: FirebaseUser): String? {
    val fallback = user.displayName?.trim()?.substringBefore(' ')
    return context.getSharedPreferences("address-names", 0).getString(user.uid, fallback)
        ?.trim()?.takeIf { it.matches(addressNamePattern) }
}

@Composable
internal fun AccountSettings(user: FirebaseUser, signOut: () -> Unit) {
    val state = remember(user.uid) { profileAttempt(user.uid) }
    Text(user.email ?: "Yaren hesabı")
    val context = androidx.compose.ui.platform.LocalContext.current
    var name by remember(user.uid) { mutableStateOf(addressName(context, user).orEmpty()) }
    OutlinedTextField(value = name, onValueChange = { value ->
        if (value.isEmpty() || value.matches(addressNamePattern)) {
            name = value
            context.getSharedPreferences("address-names", 0).edit().putString(user.uid, value.trim()).apply()
        }
    }, label = { Text("Yaren sana nasıl hitap etsin?") }, singleLine = true)
    if (state.failed) TextButton(onClick = { state.failed = false; state.attempt++ }) {
        Text("Hesap profilini yeniden eşitle")
    }
    TextButton(onClick = signOut) { Text("Çıkış yap") }
}
