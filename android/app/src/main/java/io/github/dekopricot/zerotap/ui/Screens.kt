package io.github.dekopricot.zerotap.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation

import androidx.compose.ui.unit.dp
import io.github.dekopricot.zerotap.auth.AuthState
import io.github.dekopricot.zerotap.data.ScenarioHolder

@Composable
fun LoadingScreen() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
}

@Composable
fun SignInScreen(
    message: String?,
    busy: Boolean,
    googleConfigured: Boolean,
    showDebug: Boolean,
    onSignIn: (String, String) -> Unit,
    onSignUp: (String, String) -> Unit,
    onGoogle: () -> Unit,
) {
    // 画面回転でも入力を保持する（パスワードはメモリ上の Bundle に残るだけで永続化はされない）
    var email by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Text("サインイン", style = MaterialTheme.typography.headlineMedium)
        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        OutlinedTextField(
            email, { email = it }, label = { Text("メールアドレス") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            password, { password = it }, label = { Text("パスワード") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onSignIn(email.trim(), password) }, enabled = !busy) { Text("サインイン") }
            OutlinedButton(onClick = { onSignUp(email.trim(), password) }, enabled = !busy) { Text("新規登録") }
        }
        OutlinedButton(onClick = onGoogle, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text(if (googleConfigured) "Google でログイン" else "Google でログイン（mock）")
        }
        if (busy) CircularProgressIndicator()
        if (showDebug) ScenarioPicker()
    }
}

/** デバッグビルドだけ: スタブの異常系シナリオを選ぶ。 */
@Composable
private fun ScenarioPicker() {
    var open by remember { mutableStateOf(false) }
    var current by remember { mutableStateOf(ScenarioHolder.current) }
    Box {
        TextButton(onClick = { open = true }) { Text("スタブシナリオ: ${current ?: "なし"}") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            (listOf<String?>(null) + ScenarioHolder.all).forEach { s ->
                DropdownMenuItem(text = { Text(s ?: "なし") }, onClick = {
                    ScenarioHolder.current = s; current = s; open = false
                })
            }
        }
    }
}

@Composable
fun HomeScreen(state: AuthState.SignedIn, busy: Boolean, onSignOut: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Text("ようこそ、${state.user.displayName} さん", style = MaterialTheme.typography.headlineSmall)
        Text(state.user.email)
        Text("サインイン方法: ${state.method ?: "不明"}")
        state.notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (showDebugScenario()) ScenarioPicker()
        Button(onClick = onSignOut, enabled = !busy) { Text("サインアウト") }
    }
}

private fun showDebugScenario() = io.github.dekopricot.zerotap.BuildConfig.DEBUG
