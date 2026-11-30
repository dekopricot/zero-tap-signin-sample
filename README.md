# zero-tap-signin-stub

Android のゼロタップサインイン（Restore Credentials / Sign in with Google 自動選択 / パスキー）を
アプリ側で先行開発するためのスタブサーバと API 契約。

- 計画書: [docs/PLAN.md](docs/PLAN.md)
- API 契約（OpenAPI）: [api/openapi.yaml](api/openapi.yaml)
- バックエンドへの要求事項: [docs/BACKEND_REQUIREMENTS.md](docs/BACKEND_REQUIREMENTS.md)
- スタブ実装（Kotlin / Ktor）: [server/](server/)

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
| `STUB_MODE` | `mock` | `mock`: 署名検証なし。`verify`: 実検証（M3 で実装予定、今は 501） |
| `PORT` | `8080` | |
| `RP_ID` / `RP_NAME` | `example.com` / `Zero-tap Stub` | WebAuthn の rpId |
| `ANDROID_PACKAGE_NAME` | `com.example.zerotap` | assetlinks.json 用 |
| `ANDROID_CERT_SHA256` | なし | 署名証明書 SHA-256（`AA:BB:...`、カンマ区切り） |
| `GOOGLE_WEB_CLIENT_ID` | なし | ID トークンの `aud`（verify モード） |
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
- 状態確認: `GET /stub/admin/state`、初期化: `POST /stub/admin/reset`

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
