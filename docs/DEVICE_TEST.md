# 実機確認手順（M3a / M3b / M4 / M5: 復元キー・Google ゼロタップ・パスワード・サインアウト）

## 前提
- Android 10（API 29）以上の実機またはエミュレータ（**Google Play** 入りのイメージ）。Google アカウントでログイン済み。古い OS の確認は Android 10 と 13（Play 開発者サービス経由）、新しい OS は 14 以上（OS の Credential Manager）の両方で行うのが望ましい。
- Google Play 開発者サービスの無いイメージ（AOSP）で起動すると、復元キー・自動選択・Google ボタンは使えず、メール＋パスワードだけで動くこと（クラッシュしないこと）も確認する。
- Google Cloud の OAuth クライアント（開発用）を自分のプロジェクトに作成済み:
  - Web: 作成したクライアント ID を、アプリは `android/local.properties`（Git 管理外）の `GOOGLE_WEB_CLIENT_ID=`、スタブは環境変数 `GOOGLE_WEB_CLIENT_ID` に設定する（同じ値にする）
  - Android: パッケージ `io.github.dekopricot.zerotap`、SHA-1 `B4:ED:29:47:B1:88:AC:A9:01:0A:F8:3D:30:0E:C7:FC:4A:B0:4B:5A`
- rpId `zero-tap-signin-check.web.app` の `/.well-known/assetlinks.json` がデプロイ済み（復元キー・パスキーに必要。debug.keystore の署名で入れたアプリだけが使える）。
- 端末に画面ロックを設定しておく（無いと復元キーがクラウドバックアップされず、端末間転送だけになる）。
- OAuth 同意画面が「テスト」状態なら、使う Google アカウントを**テストユーザーに追加**しておく（しないとアカウント選択後にエラーになる）。

## 起動

```sh
# 1. スタブ（Google の ID トークンも WebAuthn の署名も実検証）
cd server && STUB_MODE=verify GOOGLE_WEB_CLIENT_ID=xxxx.apps.googleusercontent.com ./gradlew run
# または GOOGLE_WEB_CLIENT_ID=xxxx.apps.googleusercontent.com docker compose up --build

# 2. 端末からスタブへ
adb reverse tcp:8080 tcp:8080

# 3. アプリ
cd android && ./gradlew :app:installDebug
adb logcat -s SignIn CredentialClient AuthViewModel   # 自動サインインの失敗理由が出る
```

状態の確認: `curl -s localhost:8080/stub/admin/state | jq`（ユーザーと登録済み資格情報）、初期化: `curl -X POST localhost:8080/stub/admin/reset`、復元キーだけサーバで失効: `curl -X POST localhost:8080/stub/admin/revoke-restore-keys`

セッション切れ（refresh も 401。`expired_session` シナリオを含む）のときも、まず復元キーで UI なしに入り直す。「セッションの有効期限が切れました」が出るのは、復元キーも自動選択も使えなかったときだけ。

**同じ端末でのデータ消去（`pm clear`）・アンインストールでは、端末の復元キーも消える**（Play 開発者サービスのログに `Failed to retrieve the restore blob from block store`）。復元キーでのサインインは、クラウドバックアップからの復元か端末間転送（D2D）でしか確認できない（R7・R8）。同じ端末でデータを消した後は、自動選択（Google・保存済みパスワード）に進む。

スタブはメモリ上に状態を持つので、**スタブを再起動するとユーザー・復元キーも消える**（アプリは次回起動時に unknown_credential を受けて端末の復元キーを消し、自動選択に進む）。

## 確認項目

### A. Google・パスワード・サインアウト（M3a / M4）

| # | 操作 | 期待結果 |
|---|---|---|
| 1 | 初回起動 | サインイン画面（自動サインインする資格情報がないので何も出ない） |
| 2 | 「Google でログイン」→ アカウント選択 | ホーム画面「サインイン方法: google」。admin/state に Google ユーザーが追加（201 自動登録） |
| 3 | アプリを強制終了して再起動 | 保存済みセッションでそのままホーム（`/v1/me`） |
| 4 | データ消去（`adb shell pm clear io.github.dekopricot.zerotap`。端末の復元キーも消える）→ 起動 | **操作なしで**ホーム「サインイン方法: google」（認可済みアカウントの autoSelect）。システムの「〜としてログイン中」表示のみ |
| 5 | サインアウト → アプリ再起動 | 自動では入らない（clearCredentialState と復元キー削除）。認可済みの Google アカウントや保存済みパスワードがあると、1 タップの「続行」シートが出る（autoSelect が止まるだけで候補は出る。閉じればサインイン画面） |
| 6 | 一度サインインしてからスタブを再起動（ユーザーも消える）→ アプリ再起動 | `/me` 401 → refresh 401 → 復元キー 404（端末のキーを削除）→ Google ゼロタップで再登録してホーム |
| 7 | 新規登録（メール＋8 文字以上のパスワード） | ホーム表示の後に「パスワードを保存しますか」シート |
| 8 | 7 で保存 → （サインアウトせずに）データ消去 → 起動 | 保存済みパスワードで自動サインイン。端末にこのアプリ向けの資格情報が 1 件だけなら操作なし、Google と両方あれば選択シート |
| 9 | 7 で Google アカウントと同じメールを使っていた場合、サインアウトして Google ログイン | 「パスワードで登録済みです」メッセージ（409 account_link_required） |
| 10 | サインイン画面の「スタブシナリオ」を `server_error` にしてパスワードでログイン（シナリオはメモリ上だけなのでアプリ再起動で「なし」に戻る） | エラーメッセージが表示され、クラッシュしない。`account_link_required` なども同様に確認できる |
| 11 | サインイン済みで `adb reverse --remove tcp:8080`（またはスタブを停止）してから再起動。※機内モードだけでは adb reverse の通信は切れない。終わったら `adb reverse tcp:8080 tcp:8080` で戻す | ホームに「オフラインです。保存済みの情報を表示しています」 |
| 12 | 起動直後にホームボタン → 戻る | 自動サインインが再試行される（logcat の `SignIn` に「背景にいたため保留」が出た場合、前面復帰で再実行） |

### B. 復元キー（M3b / M5）

| # | 操作 | 期待結果 |
|---|---|---|
| R1 | どの方法でもサインイン | admin/state の `credentials` に `kind: restore_key` が 1 件（`deviceId` はこのインストール）。logcat に `restore:` の警告が出ない |
| R2 | アプリを強制終了して再起動 | 復元キーは作り直さない（R1 の 1 件のまま） |
| R3 | （サインアウトせずに）データ消去 → 起動 | 同じ端末では復元キーも消えるので、自動選択に進む（Google 認可済みならゼロタップで「google」）。新しい deviceId で復元キーが追加される（admin/state で 2 件。古い方はサーバの TTL で消える） |
| R4 | サインアウト | admin/state でこの端末の復元キーが消える。再起動してもサインイン画面のまま |
| R5 | R7 か R8 の手順で、新端末でアプリを起動する前に `revoke-restore-keys` | 移ってきた復元キーは 404 → 端末のキーを削除して自動選択へ（Google 認可済みならゼロタップ） |
| R6 | サインイン → アンインストール → `installDebug` → 起動 | 同じ端末では復元キーも消えるので、自動選択に進む（R3 と同じ） |
| R7 | 端末間転送（D2D）: サインインした端末から新端末へ、初期設定の「データをコピー」でアプリを移行 → 新端末でアプリを起動 | UI なしでホーム「restore_key」。新端末の deviceId で復元キーが追加される |
| R8 | クラウドバックアップ: `adb shell bmgr backupnow io.github.dekopricot.zerotap`（または設定 → Google → バックアップ）→ 別端末／初期化後の端末で復元 → 起動 | R7 と同じ |
| R9 | 機内モードでサインアウト → 機内モード解除 → アプリ再起動 | 起動時にログアウトをやり直し、admin/state からこの端末の復元キーが消える。サインイン画面のまま |
| R10 | サインイン中に `revoke-restore-keys` → アプリ再起動 | 起動時にサーバへ確認して復元キーを作り直す（admin/state に 1 件戻る） |

R7 と R8 は新端末でも `adb reverse tcp:8080 tcp:8080` が必要で、移行されたアプリは debug.keystore 署名のままであること（Play 経由の再インストールでは署名が変わり assetlinks.json と一致しない）。

## うまくいかないとき
- **アカウント選択後に `[16] Account reauth failed` / `developer console is not set up correctly`**: Android クライアントの SHA-1 かパッケージ名の不一致、同意画面のテストユーザー未登録。
- **スタブが 401 `invalid_id_token`（aud が一致しない）**: スタブの `GOOGLE_WEB_CLIENT_ID` とアプリの値が違う。
- **スタブが 503 `jwks_unavailable`**: スタブを動かしている PC から `www.googleapis.com` に出られない（プロキシ等）。
- **4 でゼロタップにならない**: 端末に Google アカウントが複数ある／一度もこのアプリで認可していない／5 のサインアウト直後。
- **復元キーが作られない（`restore: 復元キーを作成できませんでした`）**: assetlinks.json がデプロイされていない／署名が違う、Google Play 開発者サービスが古い、端末が対応していない。logcat の `CredentialClient` に例外の型が出る。
- **スタブが 400 `verification_failed`（origin）**: アプリの署名証明書が `ANDROID_CERT_SHA256`（既定は debug.keystore）と違う。
