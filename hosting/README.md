# rpId ドメイン用の静的ファイル（Firebase Hosting）

WebAuthn（復元キー・パスキー）の rpId を Firebase Hosting のドメイン（`zero-tap-signin-check.web.app`、プロジェクト ID `zero-tap-signin-check` で確定済み）にするため、
`public/.well-known/assetlinks.json` を配信する。`assetlinks.json` はドメイン直下（`https://<rpId>/.well-known/assetlinks.json`）に
置く必要があるので、`<user>.github.io/<repo>/` のようなサブパスでは使えない。

- `public/.well-known/assetlinks.json`: アプリ（`io.github.dekopricot.zerotap`）と署名証明書の関連付け。中身は公開情報だけ（秘密なし）。
- `firebase.json`: Firebase の既定ではドット始まりのファイルを配信しないため `ignore` を上書きしている。
- `.firebaserc`: Firebase プロジェクト ID。実際に作ったプロジェクト ID に書き換える（ID がそのままドメイン `<ID>.web.app` になる）。

## デプロイ

```sh
npm install -g firebase-tools
firebase login
cd hosting
firebase deploy --only hosting
curl https://zero-tap-signin-check.web.app/.well-known/assetlinks.json
```

プロジェクト ID を変えたら（ID は全世界で一意なので既定の ID が使えないことがある）、次をすべて同じドメインにする:
`.firebaserc`、`server/src/main/kotlin/stub/Config.kt` の `rpId` 既定値、`docker-compose.yml` の `RP_ID`、ルート `README.md`（環境変数表とデバッグ鍵の注意書き）、
このファイル（冒頭の既定値と `curl` の例）、`docs/PLAN.md` の決定事項。
（**リポジトリのルートで** `grep -rn zero-tap-signin-check .` を実行すると一覧できる）
Google の検証ツール: https://developers.google.com/digital-asset-links/tools/generator

> ⚠️ **このデバッグ鍵は公開情報として扱う**（パスワード `android` でリポジトリに入っている）。誰でもこの鍵で同じパッケージ名のアプリに署名できるため、
> 登録してよいのは**開発専用**の rpId と**開発専用**の Google OAuth クライアントだけ。
> 本番のドメインの assetlinks.json や本番の OAuth クライアントには、リリース鍵／Play App Signing 鍵だけを登録し、この鍵は絶対に登録しないこと。

署名証明書を追加したら（リリース鍵、Play App Signing の鍵）、`sha256_cert_fingerprints` に追記し、
スタブの `ANDROID_CERT_SHA256` にも同じ値を入れる。
