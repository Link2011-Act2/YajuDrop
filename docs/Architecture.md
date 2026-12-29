# 実装の構成

アプリはGradleの `:app` だけでビルドできる。PNG処理とHTTPSプロトコルの本体は
Android APIから分離し、JVM上でもファイルとソケットを使って試験する。

| パッケージ | 責務 |
|---|---|
| `container` | PNG構文、目録、分割ストリーム、無圧縮ZIP、整合性検証 |
| `data` | 内蔵表紙、プレビュー、SAF、MediaStore、保存名 |
| `session` | 処理段階、進捗、送信方式、両方式の受信待機、設定、履歴 |
| `transfer/lan` | LocalSend v2の探索とHTTPS、Android Keystore |
| `transfer/nearby` | Google Play開発者サービスの接続とペイロード照合 |
| `transfer/tap` | Reader ModeとHCEのAPDU |
| `ui` | Compose画面、プレビューの描画、移動とモザイク |

## セッションと保存

`YajuDrop` が現在の選択と進捗をStateFlowで保持し、Activityはライフサイクルに合わせて購読する。
`Transport` と `Incoming` が送信・受信の共通境界、`Pipeline` が処理順を管理する。
同時に動かせる処理は1件。送信側と受信側の通信完了は相手の保存成功を意味しない。

- 送信は入力を一時領域へコピーして検査し、PNGを生成する。生成したPNGの画像部分を
  デコードした後、接続・転送へ進む。単独の変換では通信せず保存する。
- 受信は利用者の承認後に転送を開始する。PNGは完全受信後に画像部分を読み、
  検証・抽出・一時ファイル再照合・保存の順に処理する。複数ファイルの展開は
  PNGの読み込みと独立した段階として、展開済みバイト数を計測する。
- 標準LocalSendの通常ファイルは実際に一時PNGを作ってから抽出する。通常ファイルが
  含まれていたかどうかを履歴の `originalOnWire` に保存する。複数のPNGと通常ファイルを
  一緒に受け取った場合もまとめて公開する。混在時のアニメーションには
  新しく生成したPNGと、その先頭の元ファイルを使う。
- 変換中は `MORPH_MS` と処理済みバイト数の両方でタイル進行を制限する。通信中は
  ビューの高さに転送割合を乗じる。最終成功通知までは100%にしない。
- 表紙一覧の横幅と転送時の枠は画像の縦横比に合わせる。準備中はプリセットの寸法を使い、
  デコード後は画像の実寸を優先する。ぼかし背景は縦横比が異なる元ファイルのプレビューだけに使う。
- MediaStoreの `IS_PENDING` で全件を非公開にして書き込み、同期後にまとめて確定する。
  例外時はこの処理が作成したURIだけを削除する。再起動時には記録した未公開URIと
  アプリ内の作業ファイルを回収する。履歴は直近100件。消去しても保存したファイルは削除しない。

ユーザー操作から開始する[フォアグラウンドサービス](https://developer.android.com/develop/background-work/services/fgs/service-types)
を採用した。端末間転送は `connectedDevice`、単独変換は `dataSync`。
接続相手の承認や双方向のソケットを扱い、同じ処理系でネットワークを使わない変換も
実行するため、[UIDT Job](https://developer.android.com/develop/background-work/background-tasks/uidt) は使っていない。
Android 15以降の[時間制限](https://developer.android.com/develop/background-work/services/fgs/timeout)には
`onTimeout` で応答する。バックグラウンドでの完了・失敗は通知で知らせる。
OSによるプロセス終了後の自動再送は行わない。

## 受信待機

Activityの再開時に方式ごとの権限を確認し、`NetworkHub` がLocalSendとNearbyの受信を並行して開始する。
送信方式を切り替えると探索と送信先一覧だけが変わる。画面移動やActivityの再生成でも待機を維持する。
Wi-Fiの変更時はLAN側だけ、端末名の変更時は両方を更新する。古い接続の通知は方式別の世代番号で除外する。
最初に届いた要求だけを共通の承認画面に出す。受信・保存・履歴には実際に要求が届いた方式を使う。
利用者が確認した受信要求と現在の要求が一致した場合だけ承認する。受信前のファイル選択は保持する。
処理中の新規要求は断り、処理後は自動的に次の要求を受け付ける。
バックグラウンド移行時に承認前の要求を断り、探索と広告を停止する。
進行中の転送に必要な接続だけを完了まで維持し、LANでは既存のアップロードと中断だけを受け付ける。

## LocalSend

[プロトコルv2.2](https://github.com/localsend/protocol) と
[公式v2実装](https://github.com/localsend/localsend/blob/0ec50e5829e8cdb3e8b53379b25edccbdb42f47d/packages/core/src/http/server/v2.rs)
を参照。UDP 224.0.0.167:53317へ通知し、登録が失敗した場合はUDPで応答する。
TCPは利用中のローカルIPv4アドレスにバインドし、53317が使用中なら空きポートを通知する。
マルチキャストロックは探索終了時に解放する。
[Android 17のLAN権限](https://developer.android.com/privacy-and-security/local-network-permission) を確認してから開始する。

| HTTPSパス（共通接頭辞 `/api/localsend/v2/`） | 処理 |
|---|---|
| GET info / POST register | 端末情報と証明書指紋の交換 |
| POST prepare-upload | 件数・サイズ・名前の検査、承認、セッションIDとファイル別トークンの発行 |
| POST upload | セッションID、ファイルID、トークン、送信元、申告サイズ、任意のSHA-256を照合 |
| POST cancel | 送信元とセッションを照合して中断 |

初回登録時に自己署名証明書の有効期間と署名を検証する。探索で得た指紋があれば登録時にも照合する。
ファイル送信では必ず相手の証明書DERのSHA-256を固定する。接続先のIPアドレスは
公開CAのホスト名検証には使わない。受信側はクライアント証明書が渡された場合に
申告された指紋と照合する。未提示の相手の名前は自己申告として扱い、自動承認しない。
初回の探索自体は認証されないため、同名の相手がいる場合は端末IDを照合する。
PINを求める相手には入力されたPINをHTTPSで送る。履歴には記録しない。

## Nearby

[接続時の認証](https://developers.google.com/nearby/connections/android/manage-connections) と
[ペイロードの配送順](https://developers.google.com/nearby/connections/android/exchange-data)
に従い、1接続1転送、サービスID `jp.linkserver.yajudrop.v1`、P2P_POINT_TO_POINTを使う。
アプリが前面にある間は受信用の広告を出す。転送タブでファイルを選び、送信方式がNearbyの間だけ
[送信先の探索](https://developers.google.com/nearby/connections/android/discover-devices)を併用する。
転送を開始すると探索を止め、転送が終わると受信用の広告を再開する。
両者が番号を照合した後、BYTESで版・UUID・FILE ID（10進文字列）・長さ・表紙IDを送る。
受信側はBYTES、FILE開始、FILE成功の全件が同一のIDと長さでそろうまで読み出さない。
受信成功後にURIから作業領域へコピーし、表紙IDも照合してから `ok:<UUID>` を送る。
Nearbyによる保存先と作業領域の両方に本体が存在する間の空き容量を考慮し、
申告サイズや実際の転送量が上限を超えた時点で中止する。

## NFC

[HCE](https://developer.android.com/develop/connectivity/nfc/hce) のカテゴリotherを使用する。
LocalSendで待機中のアプリが前面にあり、端末がロック解除されているときだけ応答する。
転送タブでファイルとLocalSendを選択するとReader Modeに切り替わる。この間も両方式の受信要求は扱う。
送信側はReader ModeのIsoDepで `00 A4 04 00 0A F0 59 41 4A 55 44 52 4F 50 01 00`
を送る。応答は版1、IPv4の4バイト、TCPポートの2バイト、証明書指紋の32バイト、
成功ステータス `90 00`。ポートはビッグエンディアン。LAN登録時に同じ指紋を要求する。
NFCにはファイル名・本文・トークン・秘密鍵を流さない。Quick Shareの非公開機能は使わない。
