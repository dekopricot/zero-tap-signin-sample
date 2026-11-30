# 実機確認手順（M3a / M4: Google ゼロタップ・パスワード・サインアウト）

## 前提
- Android 17（API 37）以上の実機またはエミュレータ（**Google Play** 入りのイメージ）。Google アカウントでログイン済み。
- Google Cloud の OAuth クライアント（開発用）が作成済み:
  - Web: `YOUR_WEB_CLIENT_ID.apps.googleusercontent.com`（スタブとアプリの既定値に設定済み）
  - Android: パッケージ `io.github.dekopricot.zerotap`、SHA-1 `B4:ED:29:47:B1:88:AC:A9:01:0A:F8:3D:30:0E:C7:FC:4A:B0:4B:5A`
- OAuth 同意画面が「テスト」状態なら、使う Google アカウントを**テストユーザーに追加**しておく（しないとアカウント選択後にエラーになる）。

## 起動

```sh
# 1. スタブ（Google は実検証、WebAuthn は mock）
cd server && GOOGLE_MODE=verify ./gradlew run        # または docker compose up --build

# 2. 端末からスタブへ
adb reverse tcp:8080 tcp:8080

# 3. アプリ
cd android && ./gradlew :app:installDebug
adb logcat -s SignIn CredentialClient AuthViewModel   # 自動サインインの失敗理由が出る
```

状態の確認: `curl -s localhost:8080/stub/admin/state | jq`（ユーザーと登録済み資格情報）、初期化: `curl -X POST localhost:8080/stub/admin/reset`

## 確認項目

| # | 操作 | 期待結果 |
|---|---|---|
| 1 | 初回起動 | サインイン画面（自動サインインする資格情報がないので何も出ない） |
| 2 | 「Google でログイン」→ アカウント選択 | ホーム画面「サインイン方法: google」。admin/state に Google ユーザーが追加（201 自動登録） |
| 3 | アプリを強制終了して再起動 | 保存済みセッションでそのままホーム（`/v1/me`） |
| 4 | アプリのデータを消去（`adb shell pm clear io.github.dekopricot.zerotap`）して起動 | **操作なしで**ホームまで進む（認可済みアカウントの autoSelect = ゼロタップ）。システムの「〜としてログイン中」表示のみ |
| 5 | サインアウト → アプリ再起動 | サインイン画面のまま（clearCredentialState により自動選択されない） |
| 6 | スタブを再起動（セッション消失）してからアプリ再起動 | `/me` 401 → refresh 401 → ゼロタップで再サインインしてホーム（※5 の後なら一度ボタンでログインしてから） |
| 7 | 新規登録（メール＋8 文字以上のパスワード） | ホーム表示の後に「パスワードを保存しますか」シート |
| 8 | 7 で保存 → （サインアウトせずに）データ消去 → 起動 | 保存済みパスワードで自動サインイン。端末にこのアプリ向けの資格情報が 1 件だけなら操作なし、Google と両方あれば選択シート。※サインアウト後は clearCredentialState で自動選択が止まるので、先に一度手動でサインインする |
| 9 | 同じメールで Google ログイン（7 で Google アカウントと同じメールを使った場合） | 「パスワードで登録済みです」メッセージ（409 account_link_required） |
| 10 | サインイン画面の「スタブシナリオ」を `server_error` にしてパスワードでログイン（シナリオはメモリ上だけなのでアプリ再起動で「なし」に戻る） | エラーメッセージが表示され、クラッシュしない。`account_link_required` なども同様に確認できる |
| 11 | サインイン済みで機内モードにして再起動 | ホームに「オフラインです。保存済みの情報を表示しています」 |
| 12 | 起動直後にホームボタン → 戻る | 自動サインインが再試行される（logcat の `SignIn` に「背景にいたため保留」が出た場合、前面復帰で再実行） |

## うまくいかないとき
- **アカウント選択後に `[16] Account reauth failed` / `developer console is not set up correctly`**: Android クライアントの SHA-1 かパッケージ名の不一致、同意画面のテストユーザー未登録。
- **スタブが 401 `invalid_id_token`（aud が一致しない）**: スタブの `GOOGLE_WEB_CLIENT_ID` とアプリの値が違う。
- **スタブが 503 `jwks_unavailable`**: スタブを動かしている PC から `www.googleapis.com` に出られない（プロキシ等）。
- **4 でゼロタップにならない**: 端末に Google アカウントが複数ある／一度もこのアプリで認可していない／5 のサインアウト直後。
