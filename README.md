# zero-tap-signin-stub

Android のゼロタップサインイン（Restore Credentials / Sign in with Google 自動選択 / パスキー）を
アプリ側で先行開発するためのスタブサーバと API 契約。

- 計画書: [docs/PLAN.md](docs/PLAN.md)
- API 契約（OpenAPI）: [api/openapi.yaml](api/openapi.yaml)
- バックエンドへの要求事項: [docs/BACKEND_REQUIREMENTS.md](docs/BACKEND_REQUIREMENTS.md)
- 実機確認手順: [docs/DEVICE_TEST.md](docs/DEVICE_TEST.md)
- スタブ実装（Kotlin / Ktor）: [server/](server/)
- Android アプリ（M4）: [android/](android/)
- rpId ドメイン（Firebase Hosting）に置く assetlinks.json: [hosting/](hosting/)

## 起動

```sh
cd server
./gradlew run            # http://localhost:8080
# または
docker compose up --build
```

実機・エミュレータからは `adb reverse tcp:8080 tcp:8080` で `http://localhost:8080` に接続する
（デバッグビルドだけ cleartext を許可する network security config を使う）。

テスト: `cd server && ./gradlew test`

## 環境変数

| 変数 | 既定 | 説明 |
|---|---|---|
| `STUB_MODE` | `mock` | 下の 2 つの既定値。`mock`: 署名検証なし、`verify`: 実検証 |
| `GOOGLE_MODE` | `STUB_MODE` | `verify` で Google ID トークンを実検証（署名・iss・aud・exp・nonce・email_verified） |
| `WEBAUTHN_MODE` | `STUB_MODE` | `verify` で WebAuthn（復元キー・パスキー）の署名を実検証（webauthn4j。origin は `https://<RP_ID>` と `android:apk-key-hash:<署名証明書>`、復元キーは UV・UP なしを許容） |
| `GOOGLE_JWKS_URL` | Google の JWKS | 通常は変更不要 |
| `GOOGLE_CLOCK_SKEW_SECONDS` | `60` | ID トークンの exp / iat の許容誤差 |
| `PORT` | `8080` | |
| `RP_ID` / `RP_NAME` | `zero-tap-signin-check.web.app` / `Zero-tap Stub` | WebAuthn の rpId |
| `ANDROID_PACKAGE_NAME` | `io.github.dekopricot.zerotap` | assetlinks.json 用 |
| `ANDROID_CERT_SHA256` | `android/app/debug.keystore` の値 | 署名証明書 SHA-256（`AA:BB:...`、カンマ区切り） |
| `GOOGLE_WEB_CLIENT_ID` | （なし。verify モードでは必須） | 自分の OAuth Web クライアント ID（ID トークンの `aud`） |
| `GOOGLE_AUTO_SIGNUP` | `true` | 未登録 Google ユーザーを自動登録するか（`false` で 404 `user_not_found`） |
| `ACCESS_TOKEN_TTL_SECONDS` | `3600` | |
| `REFRESH_TOKEN_TTL_SECONDS` | `2592000`（30 日） | |
| `CHALLENGE_TTL_SECONDS` | `300` | challenge の有効期限 |
| `RESTORE_KEY_TTL_DAYS` | `180` | 復元キーの有効期限（最終利用から。`0` で即失効を再現） |
| `SLOW_DELAY_MILLIS` | `3000` | シナリオ `slow` の遅延 |

## mock モードの使い方

- シードユーザー: `demo@example.com` / `password`
- Google: `idToken` に本物の ID トークン（署名は見ない）か、`mock:<email>` を渡す。
- WebAuthn: Credential Manager が返した JSON をそのまま送れる。署名は検証しないが、
  `clientDataJSON` 内の challenge が取れれば使い捨てチェックを行う。
- 状態確認: `GET /stub/admin/state`、初期化: `POST /stub/admin/reset`、復元キーだけ失効: `POST /stub/admin/revoke-restore-keys`

## 異常系シナリオ（ヘッダ `X-Stub-Scenario`、カンマ区切りで複数可）

| 値 | 効果 |
|---|---|
| `expired_session` | 認証必須 API と refresh が 401 `session_expired` |
| `unknown_credential` | `/v1/webauthn/authentication/verify` が 404（アプリはローカルの復元キーを削除する） |
| `user_not_found` | `/v1/auth/google` が 404 |
| `account_link_required` | `/v1/auth/google` が 409 |
| `server_error` | すべての `/v1/*` が 500 |
| `slow` | すべての `/v1/*` を遅延 |

アプリのデバッグビルドに「シナリオ選択」メニューを置き、OkHttp の Interceptor でこのヘッダを付けると異常系の画面確認がしやすい。

## Android アプリ（android/）

- minSdk 29（Android 10）/ targetSdk 37、Jetpack Compose、Credential Manager（Android 13 以下は Google Play 開発者サービス経由）。
- 起動時: 保存済みセッション → なければ 復元キー（UI なし）→ Credential Manager の自動サインイン（保存済みパスワード、認可済み Google アカウントの autoSelect）→ それも無ければサインイン画面。使えない端末では各段を飛ばしてメール＋パスワードへ進む。
- デバッグ鍵 `android/app/debug.keystore`（チーム共通）で署名する。

> ⚠️ **このデバッグ鍵は公開情報として扱う**（パスワード `android` でリポジトリに入っている）。誰でもこの鍵で同じパッケージ名のアプリに署名できるため、
> 登録してよいのは**開発専用**の rpId（`zero-tap-signin-check.web.app`）と**開発専用**の Google OAuth クライアントだけ。
> 本番のドメインの assetlinks.json や本番の OAuth クライアントには、リリース鍵／Play App Signing 鍵だけを登録し、この鍵は絶対に登録しないこと。


  - SHA-1: `B4:ED:29:47:B1:88:AC:A9:01:0A:F8:3D:30:0E:C7:FC:4A:B0:4B:5A`（Google Cloud の Android OAuth クライアントに登録）
  - SHA-256: `B0:F7:E6:3C:F9:3F:0A:EB:96:AD:C7:7F:9B:A3:F5:53:79:3D:0C:D3:00:C4:2E:C5:59:17:B4:22:3C:72:4C:C7`（assetlinks.json）
- Google の Web クライアント ID は自分の OAuth クライアントの値を `android/local.properties`（Git 管理外）に `GOOGLE_WEB_CLIENT_ID=xxxx.apps.googleusercontent.com` と書く。未設定だと「Google でログイン（mock）」になり、スタブの mock モードで動く。
- デバッグビルドにはスタブの異常系シナリオを選ぶメニューがある。

```sh
cd server && STUB_MODE=verify GOOGLE_WEB_CLIENT_ID=xxxx.apps.googleusercontent.com ./gradlew run
adb reverse tcp:8080 tcp:8080
cd android && ./gradlew :app:installDebug
./gradlew :app:testDebugUnitTest   # 単体テスト
```
