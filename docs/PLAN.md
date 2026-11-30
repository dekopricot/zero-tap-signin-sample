# Android ゼロタップサインイン対応 計画書（スタブサーバ＋アプリ実装方針）

作成日: 2026-11-30 / 更新: 2026-11-30（確認事項への回答を反映） / ステータス: M1・M2 実施済み

## 0. 目的と前提

- Android アプリで「ゼロタップ（ユーザー操作なし）サインイン」を実現する。
- 本番バックエンドの仕様が見えないため、**アプリ側が先行して実装・検証できるスタブサーバ**を用意し、同時に**バックエンドへ要求する API 契約（OpenAPI）**を確定させる。
- スタブで固めた契約を、そのままバックエンドチームへの要求仕様として渡すことをゴールとする。

> 注意: 「ゼロタップ」という公式用語は Google ドキュメントにない。以下の 3 つの仕組みの総称として扱う。
> 対象範囲は §7 のとおり決定: **A と B が必須、C は任意**。既存のサインイン手段は**メール＋パスワード**。

## 1. 調査結果: Android のゼロタップ／ワンタップ系サインイン（2026-11 時点）

すべて **Jetpack Credential Manager (`androidx.credentials`)** に集約されている。旧 Google Sign-In / One Tap (`play-services-auth` の SignInClient 等) は非推奨で移行対象。

| 方式 | ユーザー操作 | 発生タイミング | サーバに必要なもの |
|---|---|---|---|
| **A. Restore Credentials（復元キー）** | **完全にゼロ**（UI なし） | 機種変更・再インストール後の初回起動／バックアップ復元時 | WebAuthn RP（登録・検証）。パスキー基盤と共通化可 |
| **B. Sign in with Google（自動選択）** `setAutoSelectEnabled(true)` | 条件を満たせばゼロ（自動サインインのボトムシート表示のみ） | 起動時、Google アカウントが 1 つだけ認可済みのとき | Google ID トークン検証（`aud`/`iss`/署名/`exp`）＋ユーザー紐付け |
| **C. パスキー／保存済みパスワード** | 1 タップ（生体認証） | 起動時の通常サインイン | WebAuthn RP、Digital Asset Links |

### A. Restore Credentials（本命）
- 要件: Android 9 (API 28)+、Google Play 開発者サービス 24.22 (242200000)+、`androidx.credentials` 1.5.0+（最新安定版推奨）、`credentials-play-services-auth`。
- 中身はパスキー互換の公開鍵クレデンシャル。**アプリのパッケージ名に紐づく**（複数アプリなら各アプリで別キー）。
- 作成: `CreateRestoreCredentialRequest(requestJson, isCloudBackupEnabled = true)`。`E2eeUnavailableException` のときだけ `false` で再試行（端末間転送のみ）。
- 取得: `GetRestoreCredentialOption(authJson)` を **単独で** `GetCredentialRequest` に入れる（他オプションと混ぜると `IllegalArgumentException`）。結果は `RestoreCredential.authenticationResponseJson`。
- 削除: サインアウト時／サーバ側セッション失効（401、パスワード変更等）時に `ClearCredentialStateRequest(TYPE_CLEAR_RESTORE_CREDENTIAL)`。デフォルトの `ClearCredentialStateRequest()` では消えない。
- 復元の 2 段構え: ① `BackupAgent.onRestoreFinished()`（`allowBackup=true` が必要）② 初回起動の `Activity.onCreate()` でフォールバック。
- サーバ側の注意:
  - 認証オプション取得は **未認証エンドポイント**（新端末はユーザーを知らない）。`allowCredentials` は空、`userHandle` からユーザー特定。
  - Android は `userVerification: required` を `discouraged` に上書きするため、**復元キーの検証では `uv=false` を許容**する。
  - 復元キーはパスキーと区別するフラグを持たせ、パスキー管理 UI に出さない。ユーザーあたり複数キー可、TTL で古いキーを掃除。
  - `challenge`・`user.id` は**パディングなし Base64URL**必須。`pubKeyCredParams` は ES256(-7) と RS256(-257)。
- FCM トークンは復元されないので、復元サインイン後に再登録が必要。

### B. Sign in with Google（自動サインイン）
- `GetGoogleIdOption.Builder().setFilterByAuthorizedAccounts(true).setAutoSelectEnabled(true).setServerClientId(WEB_CLIENT_ID)` で、過去に認可済みのアカウントが 1 つなら操作なしでサインイン。該当なしなら `NoCredentialException` → `setFilterByAuthorizedAccounts(false)` でサインアップ導線へ。
- サーバは ID トークンを検証（署名 = Google JWKS、`aud` = Web クライアント ID、`iss`、`exp`、`nonce`）し、`sub` でユーザー紐付け。
- サインアウト時は `clearCredentialState()` を呼び、自動選択ループを防ぐ。

### C. パスキー
- 復元キーと同じ WebAuthn 基盤で実装できる。`assetlinks.json`（Digital Asset Links）でアプリとドメイン（rpId）を関連付ける必要あり。
- 起動時の自動サインイン試行は `GetPublicKeyCredentialOption` + `GetPasswordOption` + `GetGoogleIdOption` をまとめて 1 回の `getCredential` で出すのが推奨パターン。

## 2. 全体のサインインフロー（アプリ）

```
アプリ起動
 ├─ セッションあり → ホーム（必要なら復元キー未作成なら作成）
 └─ セッションなし
     1) Restore Credentials を試行（UI なし）
         成功 → サーバ検証 → セッション発行 → FCM 再登録 → ホーム
         NoCredentialException → 2)
     2) Credential Manager 一括取得（パスキー / 保存済みパスワード / Google 認可済み・autoSelect）
         成功 → サーバ検証 → セッション → 復元キー作成 → ホーム
         NoCredentialException → 3)
     3) サインイン画面（メール＋パスワード、Google ボタン、パスキー）
         成功 → セッション → 復元キー作成（＋パスワード保存 CreatePasswordRequest / パスキー作成提案）→ ホーム
サインアウト / 401
 → clearCredentialState() + TYPE_CLEAR_RESTORE_CREDENTIAL + ローカルフラグ削除
```

## 3. スタブサーバ設計

### 3.1 技術選定（決定）
- **Kotlin + Ktor 3**（アプリと言語を統一）。WebAuthn 検証は **webauthn4j**、Google ID トークン検証は **google-api-client**（`GoogleIdTokenVerifier`）を verify モード（M3）で使う。ストアはインメモリ（再起動で初期化）。
- 起動は `./gradlew run` または `docker compose up`。

### 3.1.1 開発用 HTTPS ドメインがない場合の構成
- **API サーバはローカルで十分**。実機・エミュレータからは `adb reverse tcp:8080 tcp:8080` で `http://localhost:8080` に繋ぐ（デバッグビルドのみ cleartext 許可）。WebAuthn の検証はサーバ側で rpId のハッシュと origin（`android:apk-key-hash:...`）を照合するだけなので、API の URL と rpId が一致している必要はない。
- **HTTPS が必要なのは rpId ドメインの `/.well-known/assetlinks.json` だけ**（パスキーで必須。復元キーで必要かは公式に明記がなく M3 で実機確認する）。中身はパッケージ名と証明書フィンガープリントだけで秘密情報はない。候補:
  1. GitHub Pages: ユーザーサイト（`<user>.github.io`）のみ。プロジェクトページ（`<user>.github.io/<repo>/`）はドメイン直下に置けないので不可。
  2. **Firebase Hosting（採用）**: 無料枠、固定ドメイン `<プロジェクトID>.web.app`。名前を自由に付けられ、OAuth 用の Google Cloud プロジェクトをそのまま使える。
  3. Cloudflare Quick Tunnel 等: 起動ごとにドメインが変わり、作成済みの復元キー／パスキーが使えなくなるので非推奨。
- **Sign in with Google はドメイン不要**（Google Cloud の OAuth クライアント ID だけ必要）なので、ドメインの用意を待たずに M4 を進められる。

### 3.2 動作モード
| モード | 内容 | 用途 |
|---|---|---|
| `mock`（既定） | 署名検証をスキップ（challenge の使い捨てチェックは行う）。シードユーザー `demo@example.com` | UI 開発・CI |
| `verify` | WebAuthn 署名（webauthn4j）・Google ID トークンを本当に検証 | 実機での E2E 確認 |
| シナリオ注入 | ヘッダ `X-Stub-Scenario` で失敗を再現（`expired_session`, `unknown_credential`, `user_not_found`, `account_link_required`, `server_error`, `slow`） | 異常系の画面・リトライ確認 |

### 3.3 エンドポイント（＝バックエンドへの要求仕様の叩き台）

共通: JSON、セッションは `Authorization: Bearer <access_token>`、エラーは `{ "error": { "code": "...", "message": "..." } }`。

**メール＋パスワード（既存手段）**
| Method | Path | 認証 | 説明 |
|---|---|---|---|
| POST | `/v1/auth/password/signup` | 不要 | body `{ email, password, deviceId, displayName? }`。新規登録してサインイン |
| POST | `/v1/auth/password/login` | 不要 | body `{ email, password, deviceId }`。サインイン（成功後にアプリが復元キーを作成） |

`deviceId` はアプリのインストールごとの ID で、サインイン系 API すべてで必須。セッションに紐付き、認証付き API で渡す `deviceId` はセッションのものと一致する必要がある。

**WebAuthn（パスキー／復元キー共通）**
| Method | Path | 認証 | 説明 |
|---|---|---|---|
| POST | `/v1/webauthn/registration/options` | 要 | 作成オプション返却。body `{ "kind": "passkey" \| "restore_key", "deviceId": "..." }`。`excludeCredentials` はパスキーなら同ユーザーの全パスキー、復元キーなら空 |
| POST | `/v1/webauthn/registration/verify` | 要 | `registrationResponseJson` を検証し公開鍵保存（`kind` フラグ付き） |
| POST | `/v1/webauthn/authentication/options` | 不要 | 認証オプション（`allowCredentials: []`、`userVerification: preferred`） |
| POST | `/v1/webauthn/authentication/verify` | 不要 | アサーション検証 → セッション発行。`kind=restore_key` なら `uv=false` 許容 |

**Google**
| POST | `/v1/auth/google` | 不要 | body `{ "idToken": "...", "nonce": "...", "deviceId": "..." }`。検証して既存ユーザーならサインイン、未登録なら `201` で新規作成（または `404 user_not_found` を返す方針をスイッチ可能に） |

**セッション**
| POST | `/v1/auth/refresh` | refresh token | アクセストークン更新 |
| POST | `/v1/auth/logout` | 要 | セッション破棄（端末の復元キーをサーバ側でも失効） |
| GET | `/v1/me` | 要 | ユーザー情報（401 で失効シナリオ確認） |

**その他**
| GET | `/.well-known/assetlinks.json` | — | パッケージ名と SHA-256 署名証明書フィンガープリントを環境変数で設定 |
| POST | `/v1/devices/push-token` | 要 | FCM トークン再登録 |
| GET | `/stub/admin/state` | — | スタブ専用: ユーザー・クレデンシャル・セッション数の一覧 |
| POST | `/stub/admin/reset` | — | スタブ専用: 初期化（シードユーザーのみ残す） |

### 3.4 データモデル（最小）
- `users(id, user_handle(base64url), email, display_name, google_sub)`
- `credentials(id(base64url), user_id, kind[passkey|restore_key], public_key, sign_count, device_id, created_at, last_used_at, expires_at)` — 復元キーの expires_at はその端末の利用（認証付き API・refresh・復元サインイン）で延長
- `challenges(challenge, user_id?, purpose, expires_at)` — 5 分 TTL、使い捨て
- `sessions(access_token, refresh_token, user_id, device_id, sign_in_method, expires_at, refresh_expires_at)`

### 3.5 成果物
- `server/`（Kotlin/Ktor のスタブ実装、Dockerfile、`docker compose up` で起動）
- `api/openapi.yaml`（契約。バックエンドチームへ渡す）
- `docs/BACKEND_REQUIREMENTS.md`（復元キーの扱い、uv=false 許容、未認証 options 等の非自明な要件）

## 4. アプリ側実装方針

- **ライブラリ**: `androidx.credentials:credentials` / `credentials-play-services-auth`（最新安定版）、`com.google.android.libraries.identity.googleid:googleid`。旧 `GoogleSignInClient` / One Tap は使わない。
- **構成**: `AuthRepository`（サーバ API）＋ `CredentialManagerDataSource`（Credential Manager 呼び出し）＋ `SignInCoordinator`（§2 のフロー制御、状態マシン）。API クライアントは OpenAPI から生成、接続先（スタブ／本番）はビルドバリアントで切替。
- **復元キー**:
  - サインイン成功時と、起動時にサインイン済みのとき、必要なら作成（このインストールで未作成、30 日以上前に作成、サーバ側で失効のいずれか）。
  - 作成時刻の記録は **バックアップ対象外**のストレージに置く（12 以上は `data_extraction_rules.xml`、11 以下は `backup_rules.xml` の両方で除外）。でないと新端末でキーを作り直さない。
  - 復元は初回起動時に試す。`BackupAgent.onRestoreFinished()` での先回り（起動前のサインイン）は未実装（必要になったら追加）。
  - 復元キーが使えない端末でも、起動のたびに 1 回試す（失敗の種類で「非対応」と「一時的な失敗」を見分けにくく、止めると対応端末でキーを作り損ねるため）。サーバへの問い合わせ（取得用と作成用で最大 2 回）の負担は許容する。
- **サインアウト／401**: `clearCredentialState()` と `TYPE_CLEAR_RESTORE_CREDENTIAL` の両方、ローカルフラグ削除。
- **対応 OS**: minSdk 29（Android 10）。Credential Manager は Android 13 以下では `credentials-play-services-auth`（Google Play 開発者サービス）経由、14 以上は OS の仕組みで動く。復元キー・パスキー・Google の自動選択はいずれも Google Play 開発者サービスがあれば Android 9 以上で使えるので、**API レベルでの分岐は入れない**。
  - 使えない端末（Play 開発者サービスが古い・無い、プロバイダが復元キーに未対応など）では、Credential Manager が `*UnsupportedException` / `*ProviderConfigurationException` / `CreateCredentialException` を返す。アプリはそれを「使えない」として扱い、次の手段（復元キー → 自動選択 → メール＋パスワード画面）へ静かに進む。クラッシュさせない。
  - セッションのバックアップ除外は、12 以上は `data_extraction_rules.xml`、11 以下は `backup_rules.xml`（`fullBackupContent`）の両方に書く。
- **メール＋パスワード**: サインイン成功時に `CreatePasswordRequest` で Credential Manager（Google パスワードマネージャー）に保存を提案し、次回以降は `GetPasswordOption` で 1 タップにする。
- **計測**: 各段（復元キー／自動選択／手動）の成功率・失敗理由をログ送信し、ゼロタップ到達率を KPI にする。
- **テスト**: スタブの `mock` モード＋シナリオで UI テスト、`verify` モードで実機 E2E。復元は `adb shell bmgr` や Android Studio の Cloud backup / D2D テスト機能で確認。

## 5. マイルストーン

| # | 内容 | 完了条件 | 状態 |
|---|---|---|---|
| M0 | 方針合意 | 本計画のレビュー、§7 の確認事項に回答 | ✅ |
| M1 | API 契約ドラフト | `api/openapi.yaml` と `docs/BACKEND_REQUIREMENTS.md` | ✅ |
| M2 | スタブサーバ（mock モード） | 全エンドポイントが動作、シナリオ注入可、テスト通過 | ✅ |
| M3a | スタブ verify モード: Google ID トークン実検証 | 本物の ID トークンで 200/201、偽造で 401 | ✅（単体テスト。実トークンでの確認は Google Cloud の OAuth クライアント作成後） |
| M3b | スタブ verify モード: WebAuthn 実検証＋ assetlinks 配信 | rpId ドメイン確保（§3.1.1）、実機の復元キー／パスキーで検証成功 | 🟡 実装・単体テスト済み（ソフトウェア認証器の署名で検証）。rpId は Firebase Hosting にデプロイ済み。実機確認待ち |
| M4 | アプリ: メール＋パスワード、Sign in with Google（自動選択）、セッション管理 | 認可済みアカウントで操作なしサインイン、サインアウトでループしない | 🟡 実装・ビルド・単体テスト済み。実機確認待ち |
| M5 | アプリ: Restore Credentials | 再インストール／端末移行後に UI なしでサインイン（D2D とクラウド両方確認） | 🟡 作成・復元・削除を実装、単体テスト済み。実機確認待ち。BackupAgent（onRestoreFinished）は未実装で、初回起動時の試行のみ |
| M6 | アプリ: パスキー（任意） | 作成・1 タップサインイン | |
| M7 | 異常系・計測 | シナリオ全種で期待画面、KPI ログ送信 | |
| M8 | 本番バックエンドへの切替 | 契約差分の解消、ステージングで E2E | |

M3a と M4 はドメイン不要なので先に進められる。M3b・M5・M6 は rpId ドメインの確保が前提。

## 6. リスク

- チーム共通のデバッグ鍵（`android/app/debug.keystore`）はリポジトリに入っているため公開鍵扱い。開発用の rpId・OAuth クライアントにだけ登録し、本番には登録しない。

- rpId 用の HTTPS ドメインとアプリ署名証明書（デバッグ／リリース／Play App Signing）の assetlinks 登録が開発のボトルネックになりがち → M3 で最優先で確保。
- バックエンドが WebAuthn 未対応だと復元キーは使えない → Google 自動選択だけ先行リリースする分岐を用意。
- 復元キーはクラウドバックアップ無効ユーザーでは D2D でしか移らない → 到達率を計測し期待値を調整。

## 7. 決定事項（2026-11-30 回答）

1. 対象範囲: 復元キー（A）＋ Google 自動選択（B）が必須、パスキー（C）は任意。
2. 既存のサインイン手段: メール＋パスワード。
3. スタブの技術: Kotlin（Ktor）。
4. 開発用 HTTPS ドメイン: 用意できない → §3.1.1 の構成（ローカル API ＋ assetlinks だけ静的ホスティング）。
5. minSdk: 29（Android 10）。当初 37 としていたが、Android 10 まで対応する前提に変更（2026-11-30）。Google Play 開発者サービスなし端末はサポート対象外（メール＋パスワードへのフォールバックのみ）。

6. rpId ドメイン: Firebase Hosting（ゼロタップ確認用とわかる名前にするため。GitHub Pages のユーザーサイト案から変更）→ rpId = `zero-tap-signin-check.web.app`（2026-11-30 Firebase プロジェクト ID `zero-tap-signin-check` で確定）、パッケージ名 `io.github.dekopricot.zerotap`。配信ファイルは `hosting/`。
7. 未登録 Google ユーザー: 自動登録（201）。同じメールのパスワードユーザーがいる場合は 409 `account_link_required`（連携 UI は後続で検討）。

### 実機確認に必要な準備（ユーザー側）
- Google Cloud で OAuth クライアントを 2 つ作る: Web アプリケーション（ID をスタブとアプリに設定）、Android（パッケージ名と debug.keystore の SHA-1）。
- 同じ Google Cloud プロジェクトで Firebase Hosting を有効化し、`hosting/` をデプロイ（M3b / M5 用。手順は hosting/README.md）。

## 参考
- Restore Credentials 実装: https://developer.android.com/identity/sign-in/restore-credentials-implementation
- Restore Credentials 紹介ブログ: https://android-developers.googleblog.com/2024/11/maintain-strong-user-relationships-with-restore-credentials.html
- Credential Manager / 旧 Google Sign-In からの移行: https://developer.android.com/identity/sign-in/legacy-gsi-migration
- Credential Manager 概要: https://developer.android.com/identity
