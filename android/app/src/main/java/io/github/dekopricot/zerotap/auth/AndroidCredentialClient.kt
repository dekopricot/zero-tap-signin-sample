package io.github.dekopricot.zerotap.auth

import android.app.Activity
import android.content.Context
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CreatePasswordRequest
import androidx.credentials.CreateRestoreCredentialRequest
import androidx.credentials.CreateRestoreCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPasswordOption
import androidx.credentials.GetRestoreCredentialOption
import androidx.credentials.PasswordCredential
import androidx.credentials.RestoreCredential
import androidx.credentials.exceptions.ClearCredentialException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialInterruptedException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import androidx.credentials.exceptions.restorecredential.E2eeUnavailableException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException

/** activity: 呼び出し時点の前面 Activity（無ければ null）。 */
class AndroidCredentialClient(
    context: Context,
    private val activity: () -> Activity?,
) : CredentialClient {
    private val app = context.applicationContext
    private val cm = CredentialManager.create(app)

    override suspend fun silentSignIn(nonce: String?, googleWebClientId: String?): CredentialResult {
        val options = buildList {
            add(GetPasswordOption(isAutoSelectAllowed = true))
            if (!googleWebClientId.isNullOrBlank() && nonce != null) {
                add(
                    GetGoogleIdOption.Builder()
                        .setServerClientId(googleWebClientId)
                        .setFilterByAuthorizedAccounts(true) // 過去に認可したアカウントだけ
                        .setAutoSelectEnabled(true) // 1 アカウントなら操作なしでサインイン
                        .setNonce(nonce)
                        .build()
                )
            }
        }
        return get(GetCredentialRequest(options))
    }

    override suspend fun signInWithGoogleButton(nonce: String, googleWebClientId: String): CredentialResult =
        get(GetCredentialRequest(listOf(GetSignInWithGoogleOption.Builder(googleWebClientId).setNonce(nonce).build())))

    override suspend fun savePassword(id: String, password: String) {
        val a = activity() ?: return
        try {
            cm.createCredential(a, CreatePasswordRequest(id, password))
        } catch (e: CreateCredentialException) {
            // キャンセルや非対応端末は無視する（保存は任意）
            Log.i(TAG, "password not saved: ${e.type}")
        }
    }

    override suspend fun clearState() {
        try {
            cm.clearCredentialState(ClearCredentialStateRequest())
        } catch (e: ClearCredentialException) {
            Log.w(TAG, "clearCredentialState failed", e)
        }
    }

    override suspend fun createRestoreKey(requestJson: String): String? {
        // 復元キーは UI を出さないので Application の Context でよい
        suspend fun create(cloud: Boolean) =
            (cm.createCredential(app, CreateRestoreCredentialRequest(requestJson, isCloudBackupEnabled = cloud)) as CreateRestoreCredentialResponse).responseJson
        return try {
            try {
                create(cloud = true)
            } catch (e: E2eeUnavailableException) {
                // 画面ロック未設定などで E2EE のクラウドバックアップが使えない。端末間転送（D2D）だけにする。
                Log.i(TAG, "E2EE unavailable; restore key is device-to-device only")
                create(cloud = false)
            }
        } catch (e: CreateCredentialException) {
            Log.w(TAG, "restore key not created: ${e.type}", e)
            null
        } catch (e: ClassCastException) {
            Log.w(TAG, "unexpected response for restore key", e)
            null
        }
    }

    override suspend fun getRestoreKey(requestJson: String): CredentialResult =
        // GetRestoreCredentialOption は他のオプションと混ぜられない（IllegalArgumentException）ので単独で。UI なし。
        get(GetCredentialRequest(listOf(GetRestoreCredentialOption(requestJson))), needsUi = false)

    override suspend fun clearRestoreKey() {
        try {
            cm.clearCredentialState(ClearCredentialStateRequest(ClearCredentialStateRequest.TYPE_CLEAR_RESTORE_CREDENTIAL))
        } catch (e: ClearCredentialException) {
            Log.w(TAG, "clear restore key failed", e)
        }
    }

    private suspend fun get(request: GetCredentialRequest, needsUi: Boolean = true): CredentialResult = try {
        val ctx: Context = if (needsUi) activity() ?: return CredentialResult.NoForegroundUi else app
        val credential = cm.getCredential(ctx, request).credential
        when {
            credential is RestoreCredential -> CredentialResult.RestoreKey(credential.authenticationResponseJson)
            credential is PasswordCredential -> CredentialResult.Password(credential.id, credential.password)
            credential is CustomCredential && credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL ->
                try {
                    CredentialResult.GoogleIdToken(GoogleIdTokenCredential.createFrom(credential.data).idToken)
                } catch (e: GoogleIdTokenParsingException) {
                    CredentialResult.Error("Google ID トークンを解析できません")
                }
            else -> CredentialResult.Error("未対応の資格情報: ${credential.type}")
        }
    } catch (e: NoCredentialException) {
        CredentialResult.None
    } catch (e: GetCredentialCancellationException) {
        CredentialResult.Cancelled
    } catch (e: GetCredentialInterruptedException) {
        // 実行中に中断された。前面にいれば呼び出し側ですぐ再試行、背景なら前面復帰時に再試行する。
        if (needsUi && activity() == null) CredentialResult.NoForegroundUi else CredentialResult.Interrupted
    } catch (e: GetCredentialProviderConfigurationException) {
        CredentialResult.Unavailable
    } catch (e: GetCredentialUnsupportedException) {
        CredentialResult.Unavailable
    } catch (e: GetCredentialException) {
        Log.w(TAG, "getCredential failed", e)
        CredentialResult.Error(e.message ?: e.type)
    }

    private companion object { const val TAG = "CredentialClient" }
}
