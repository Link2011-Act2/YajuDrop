# 実装の構成

アプリはGradleの `:app` だけでビルドできる。PNG処理とHTTPSプロトコルの本体は
Android APIから分離し、JVM上でもファイルとソケットを使って試験する。

| パッケージ | 責務 |
|---|---|
| `container` | PNG構文、目録、分割ストリーム、無圧縮ZIP、整合性検証 |
| `data` | 内蔵表紙、プレビュー、SAF、MediaStore、保存名 |
| `session` | 処理段階、進捗、送信方式、並行受信、設定、履歴 |
| `transfer/lan` | LocalSend v2の探索とHTTPS、Android Keystore |
| `transfer/quickshare` | 公開端末の検出、Quick Shareのフレーム、番号照合、転送管理 |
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
- LocalSendやQuick Shareの通常ファイルは実際に一時PNGを作ってから抽出する。通常ファイルが
  含まれていたかどうかを履歴の `originalOnWire` に保存する。複数のPNGと通常ファイルを
  一緒に受け取った場合もまとめて公開する。混在時のアニメーションには
  新しく生成したPNGと、その先頭の元ファイルを使う。
- 変換中は `MORPH_MS` と処理済みバイト数の両方でタイル進行を制限する。通信中は
  ビューの高さに転送割合を乗じる。最終成功通知までは100%にしない。
  Quick Shareでは[回線品質の通知](https://developers.google.com/android/reference/com/google/android/gms/nearby/connection/ConnectionLifecycleCallback)
  を利用する。1 MBを超える転送で低・中速の接続から高速化を試す間は、最初の60秒を上限に
  残り時間の表示を控える。高速化後は実測速度を取り直す。品質の通知から速度や転送量を推測しない。
  通知は状態、パーセント、キャンセル可否など画面に表示する値が変化したときだけ更新する。
- 表紙一覧の横幅と転送時の枠は画像の縦横比に合わせる。準備中はプリセットの寸法を使い、
  デコード後は画像の実寸を優先する。ぼかし背景は縦横比が異なる元ファイルのプレビューだけに使う。
- PDFの先頭ページは[Androidの推奨](https://developer.android.com/reference/android/graphics/pdf/PdfRenderer)
  に従い、独立した権限のないプロセスで描画する。入力は読み取り専用の記述子、
  出力は最大640×640の共有メモリとする。描画エラーやタイムアウト時もファイルは転送できる。
- MediaStoreの `IS_PENDING` で全件を非公開にして書き込み、同期後にまとめて確定する。
  例外時はこの処理が作成したURIだけを削除する。再起動時には記録した未公開URIと
  アプリ内の作業ファイルを回収する。MediaStoreに接続できない場合はURIを保持し、
  次の保存時にも未公開かどうかを確認して回収する。すでに公開済みのファイルは残す。
  履歴は直近100件。消去しても保存したファイルは削除しない。

ユーザー操作から開始する[フォアグラウンドサービス](https://developer.android.com/develop/background-work/services/fgs/service-types)
を採用した。端末間転送は `connectedDevice`、単独変換は `dataSync`。
接続相手の承認や双方向のソケットを扱い、同じ処理系でネットワークを使わない変換も
実行するため、[UIDT Job](https://developer.android.com/develop/background-work/background-tasks/uidt) は使っていない。
Android 15以降の[時間制限](https://developer.android.com/develop/background-work/services/fgs/timeout)には
`onTimeout` で応答する。バックグラウンドでの完了・失敗は通知で知らせる。
OSによるプロセス終了後の自動再送は行わない。

## 受信待機

Activityの再開時に方式ごとの権限を確認し、`NetworkHub` がLocalSendとQuick Shareの受信を並行して開始する。
送信は自動選択が既定。ファイルを選ぶと両方式で探索し、見つかった端末をまとめて表示する。
設定で自動選択をオフにすると、前回手動で選んだ方式の送信先だけを表示する。
送信方式を切り替えても両方式で受信できる。画面移動やActivityの再生成でも待機を維持する。
Wi-Fiの変更時はLAN側だけ、端末名の変更時は有効な全方式を更新する。古い接続の通知は方式別の世代番号で除外する。
最初に届いた要求だけを共通の承認画面に出す。受信・保存・履歴には実際に要求が届いた方式を使う。
Quick Shareは制御用の接続だけでもWi-Fiを切り替えることがあるため、LocalSendの依頼が
先に届いたら、確認中からQuick Shareの待機を一時停止する。拒否・取り消し・時間切れの場合は確認終了時に、
承認した場合は転送終了時に、前面で引き続き有効なら待機を再開する。
利用者が確認した受信要求と現在の要求が一致した場合だけ承認する。受信前のファイル選択は保持する。
処理中の新規要求は断り、処理後は自動的に次の要求を受け付ける。
バックグラウンド移行時に承認前の要求を断り、探索と広告を停止する。
進行中の転送に必要な接続だけを完了まで維持し、LANでは既存のアップロードと中断だけを受け付ける。

## 送信先の統合

LocalSendの `deviceModel` が `YajuDrop` の場合は専用アイコンを表示する。
YajuDropは前面での待機中、同じQuick Shareの公開広告を両経路で使用する。
その標準Base64文字列のSHA-256先頭16バイトをパディングなしBase64URLに変換し、
LocalSendの任意フィールド `yajuSession` に含める。端末名の変更や待機の終了時に更新する。
自動選択時はこの値が一致したYajuDropを一つにまとめる。表示はLocalSendのアドレスを含む。
LANが切断された場合や、25秒ごとの広告が60秒以上届かず次の定期確認を迎えた場合は
残っているQuick Shareの候補を表示する。名前だけでは統合しない。
これらの情報は表示と経路選択のヒントに限り、証明書やPINの照合には使用しない。
### 経路の比較と接続失敗時の切り替え

送信時に名前とセッションが一致する専用経路が1件あり、LAN側に `yajuProbe: 1` があれば、
生成したPNGの表示に合わせ、両経路に24 KiBずつ送る。内容は `YJD-PROBE-1` と乱数。
最後の16バイトを標準Base64化した応答を照合する。ファイル内容や進捗には含めない。

- LocalSendは証明書を固定したHTTPSの `POST /api/localsend/v2/yaju-probe` を使う。
  受信側はクライアント証明書と固定長を要求し、JSONの `ack` と `session` を返す。
- Quick ShareはYajuDrop専用経路で
  [NON_DISRUPTIVE](https://developers.google.com/android/reference/com/google/android/gms/nearby/connection/ConnectionType)
  を要求する。暗号化後、ファイルの紹介前に1回だけBYTESを送り、`YJD-ACK-1` に続く応答を照合する。
  この経路を使う場合は同じ接続で通常の番号照合と承認に進む。標準サービスには測定データを送らない。

両方とも接続確立後、書き込み開始から応答到着までの時間を比較する。
短い往復を含む実測値で、長時間の持続速度とは異なる。演出終了後の追加待ちは400 msまで。
両方測れた場合は短い方、片方だけなら測れた方、同値または両方未測定なら原則LANを選ぶ。
この制限には実際の接続、承認、転送は含まない。

LANは送信依頼のHTTPヘッダー書き込み開始前、専用経路はファイル紹介前と確認できる
回線障害に限り、もう一方を一度試す。拒否・証明書不一致・利用者のキャンセル・送達不明時は
再送しない。手動選択と片方だけで発見した相手は指定経路を維持する。

## LocalSend

[プロトコルv2.2](https://github.com/localsend/protocol) と
[公式v2実装](https://github.com/localsend/localsend/blob/0ec50e5829e8cdb3e8b53379b25edccbdb42f47d/packages/core/src/http/server/v2.rs)
を参照。UDP 224.0.0.167:53317へ通知し、登録が失敗した場合はUDPで応答する。
TCPは利用中のローカルIPv4アドレスにバインドし、53317が使用中なら空きポートを通知する。
[既定ネットワークの通知](https://developer.android.com/reference/android/net/ConnectivityManager.NetworkCallback)
から通信方式とアドレスがそろったときだけ待機する。携帯回線単独のプライベートIPv4アドレスは使わない。
UDPと送信側のHTTPSを[同じネットワーク](https://developer.android.com/reference/android/net/Network)に固定し、
Quick Shareで一時的に接続が変わっても別の回線へ探索や送信が流れないようにする。
マルチキャストロックはWi-Fi接続時だけ取得し、探索終了時に解放する。
[Android 17のLAN権限](https://developer.android.com/privacy-and-security/local-network-permission) を確認してから開始する。

| HTTPSパス（共通接頭辞 `/api/localsend/v2/`） | 処理 |
|---|---|
| GET info / POST register | 端末情報と証明書指紋の交換 |
| POST prepare-upload | 件数・サイズ・名前の検査、承認、セッションIDとファイル別トークンの発行 |
| POST upload | セッションID、ファイルID、トークン、送信元、申告サイズ、任意のSHA-256を照合 |
| POST cancel | 送信元とセッションを照合して中断 |

承認前は相手がまだセッションIDを持たない。`prepare-upload` の本文を読み終えてから返信するまでに
接続が閉じた場合は、未承認の依頼を取り下げる。すでに承認した場合は、次の接続でのアップロードを待つ。

初回登録時に自己署名証明書の有効期間と署名を検証する。探索で得た指紋があれば登録時にも照合する。
ファイル送信では必ず相手の証明書DERのSHA-256を固定する。接続先のIPアドレスは
公開CAのホスト名検証には使わない。受信側はクライアント証明書が渡された場合に
申告された指紋と照合する。未提示の相手の名前は自己申告として扱い、自動承認しない。
初回の探索自体は認証されないため、同名の相手がいる場合は端末IDを照合する。
PINを求める相手には入力されたPINをHTTPSで送る。履歴には記録しない。

## Quick Share

Google Play開発者サービスの公開
[Connections API](https://developers.google.com/nearby/connections/overview) を使い、
その上で[共有プロトコル](https://github.com/google/nearby/blob/6b32ce8a7484d7f1f9fb9625576287e04f4b7179/sharing/proto/wire_format.proto)
のファイル送受信に必要な範囲を実装している。標準アプリを開く共有インテントや非公開APIには依存しない。
Googleがサードパーティー向けに互換性を保証している機能ではない。

### 待機と通信経路

- `ShareRoutes` は前面で2つの非公開サービスをバインドする。専用経路は
  `:directshare` でアプリのパッケージ名をサービスIDとし、純正互換経路は
  `:quickshare` で `NearbySharing` を扱う。両方で同じ公開広告を使い、別々の
  Connectionsクライアントで探索と待機を行う。片方の起動失敗時も他方を利用できる。
  探索は専用経路を1.8秒先行させ、同一広告の重複は専用経路を優先する。
  専用経路を見失った場合は残っている互換経路を表示する。送信開始後の経路変更は行わない。
  どちらも同じ番号照合、承認、転送フレーム、PNGの検証を使用する。
  AIDLで渡すのは識別子、
  ファイル情報、ユーザーの判断、進捗に限る。作業ディレクトリはアプリが発行したUUIDから解決する。
  Quick Shareでは公開名のある端末を対象にする。
  端末名は相手が指定した表示情報として扱い、接続の承認には毎回番号の照合を必要とする。
- 前面ではAndroidのBLEスキャンを[Fast Initiation](https://github.com/google/nearby/blob/6b32ce8a7484d7f1f9fb9625576287e04f4b7179/sharing/internal/api/fast_init_ble_beacon.h)
  のサービスデータ（FE2C、モデルID FC128E）に限定して併用する。標準サービスと広告の登録先が
  競合する場合に備え、送信画面を開いた合図の2.8秒後（専用経路では4秒後）に、接続中でなければ受信広告を再登録する。
  信号が連続する間は繰り返さない。広告だけで端末を識別したり、接続を承認したりしない。
- Quick Shareで送信先を探す間は、[通知を求めない形式](https://github.com/google/nearby/blob/6b32ce8a7484d7f1f9fb9625576287e04f4b7179/sharing/fast_initiation/nearby_fast_initiation.h)
  の非接続型BLE広告を最長8秒送る。広告には毎回異なる乱数を使い、ユーザー名、ファイル名、
  認証情報を含めない。広告枠に空きがない場合もConnectionsの探索は続く。検出がないまま
  10秒経過したときに限り、接続開始前の探索を1回だけやり直す。
  送信方式の変更時は探索と送信用の広告を止め、待機終了時に受信広告、スキャン、
  サービスのバインドも終了する。標準サービスの無効化や設定変更は行わない。
- 前面で待機している間に専用プロセスとの接続が失われた場合は、その方式だけを再起動する。
  自動復帰は1分に1回まで。権限が失われた場合やバックグラウンドに移った場合は中止する。
  転送中に切れた場合は失敗として処理し、ファイルを自動で再送しない。
- Bluetooth、BLE、同一LAN、Wi-Fi Directや一時アクセスポイントへの切り替えは
  Google Play開発者サービスが相手と交渉する。受信と大きなファイルの送信では
  [ConnectionType.DISRUPTIVE](https://developers.google.com/android/reference/com/google/android/gms/nearby/connection/ConnectionType)
  を指定する。接続中のWi-Fiが一時的に切れることがある。
  対応媒体の一覧と実際に採用された媒体は異なる。Wi-Fi Directのグループをアクセスポイントとして
  使う `WIFI_HOTSPOT` と、直接の `WIFI_DIRECT` は区別する。アプリから特定の媒体は強制しない。
  [BandwidthInfo](https://developers.google.com/android/reference/com/google/android/gms/nearby/connection/BandwidthInfo)
  が返すのは回線品質。高速になったという通知だけでは接続媒体を特定できない。

### 標準の受信画面との競合

同じ端末で標準の受信画面が先に広告を登録していると、同一サービス名での
登録に失敗する場合がある。初回登録でAPIエラーになった場合だけ1秒後、さらに
3秒後に再試行する。分割画面の終了時にも、未待機であれば受信状態を再評価する。
相手側で登録が競合している間は送信先の一覧に両方が出るとは限らない。

### 直接転送での接続開始側の選択

ファイルの送信側と、無線接続を要求する側は別々に選べる。古い端末で既存のWi-Fiと
一時アクセスポイントを同時に動かすと、相手が接続を再試行して転送に時間がかかる場合がある。
次の条件がそろえば、一時アクセスポイントを新しい端末側に作りやすくするため、
ファイルを受け取る側から接続を要求する。媒体を決めるのはGoogle Play開発者サービスである。

- 両方のYajuDropが対応し、送信側がAndroid 12以降、受信側がAndroid 10または11。
- 送信側の既定ネットワークがWi-Fi以外または未接続で、PNGが8 MiB以上。

[公開広告の端末名の後ろ](https://github.com/google/nearby/blob/main/sharing/advertisement.cc)
に任意のTLVを付ける。型は `F1`、長さは4、値は `59 44 01` と役割1バイト
（1はホスト候補、2はクライアント候補、3は折り返し接続要求）。
送信側は専用の非接続型BLE広告で、相手と自分の公開広告の乱数を各6バイト、この順に送る。
受信側は自分が宛先のときだけ最大4.5秒探索する。探索は12秒に1回まで。
送信側は相手の広告と役割を照合し、折り返しがなければ最大8秒で通常の接続要求に戻る。
標準のQuick Shareや未対応の広告に対しては最初から通常の接続要求を使う。

送信先では役割1・2の広告をYajuDropとして先に表示する。同名の端末は統合しない。
同じ広告が別の接続先IDで再登録された場合は古い行を置き換える。接続時には選択時の
YajuDrop広告全体と照合し、別セッションや標準Quick Shareへの切り替わりを検出したら
ファイル情報を送る前に中止する。標準端末ではYajuDropへの切り替わりだけを区別し、
標準側の広告の乱数が変化してもそれだけでは拒否しない。

広告は認証に使わない。折り返し接続では、接続確定前に最初の制御フレームを破棄されないよう、
要求した側から鍵確認フレームを送る。番号照合・双方の承認・PNG送信の向きは変わらない。
Android 10〜13で8 MiB以上受信するときだけ[高性能Wi-Fiロック](https://developer.android.com/reference/android/net/wifi/WifiManager#WIFI_MODE_FULL_HIGH_PERF)
を要求し、完了・失敗・中断時に解放する。Android 14以降では低遅延モードへ置き換わるため要求しない。

### セッションと承認

1. バイナリの端末情報を交換し、Connectionsで暗号化接続を確立する。UKEY2と暗号化、
   完全性検証はGoogle Play開発者サービスが処理する。公開された
   [ConnectionInfo](https://developers.google.com/android/reference/com/google/android/gms/nearby/connection/ConnectionInfo)
   の認証トークンから[共有セッション](https://github.com/google/nearby/blob/6b32ce8a7484d7f1f9fb9625576287e04f4b7179/sharing/share_session.cc)
   と同じ4桁の番号を計算する。トークンや番号は履歴に記録しない。
2. 暗号化されたBYTESでV1の制御フレームを交換する。連絡先証明書を持たない公開共有なので
   `PAIRED_KEY_RESULT` は `UNABLE` を返す。本人確認を省略する経路は持たない。
3. 送信時は `INTRODUCTION` で生成済みPNGの名前、サイズ、MIME、ペイロードIDを提示する。
   相手の承認と送信側の番号確認がそろってから、Androidが高速化の開始に使う
   `PROGRESS_UPDATE.start_transfer` を送り、PNGをFILEで送信する。
   この制御フレームの進捗値は画面に使わない。
4. 受信時は案内と送信側の承認が前後しても、案内の検証と受信側の判断を待つ。
   承認前のFILE、範囲外のファイル数・サイズ、不正な名前、未申告IDや重複を拒否する。
   制御フレームは最大32 KiB。ファイル以外の共有、再開要求、後続バッチは対象外。
5. 進捗は申告済みFILEのバイト数の合計から求める。読み取り可能な場合のみ専用の
   読み取りハンドルで先頭256バイトを確認する。ヘッダーのCRCを検査し、該当する内蔵画像か
   通常ファイル用の表紙を表示する。先頭を読めない間は表紙を推測しない。
   全件のFILE到着、SUCCESSと長さの一致後、小さいファイルなどで表紙がまだ判明していなければ、
   コピー元の先頭を最大256バイト確認してから読み取り位置を戻す。受信URIから一時領域にコピーしながら
   SHA-256とCRC-32を計算する。受信（`TRANSFER`）、受信したファイルの読み込み（`READ`）、
   PNGの検証（`VERIFY`）で、通知と画面の見出し、進捗の集計を切り替える。
   受信時の着地演出中に読み込みが終われば、読み込み表示を省略する。
   通常ファイルも格納済みPNGも同じ一時コピーを検証・復元・保存処理に渡す。

ファイル以外のデータを受け取った場合や、転送停止・タイムアウト時には未完了の結果を公開しない。
中断時はペイロードをキャンセルし、接続と受信URIを解放する。接続の承認は60秒、
ファイルの進捗が途絶えた場合は90秒を上限とする。

### 参照した公開実装

Google Nearbyの[共有処理](https://github.com/google/nearby/tree/6b32ce8a7484d7f1f9fb9625576287e04f4b7179/sharing)
と[通信処理](https://github.com/google/nearby/tree/6b32ce8a7484d7f1f9fb9625576287e04f4b7179/connections)、
[NearDrop](https://github.com/grishka/NearDrop/blob/add655c6c5a40b9ba03c0329b598f2817185f5a9/PROTOCOL.md)、
[QShare](https://github.com/kanin-design/QShare/tree/2a26e30a978d2344c05f6927c44cedc25fecaf35)、
[pyquickshare](https://github.com/teaishealthy/pyquickshare/tree/6110397fa8f782722b519559bc19af9ac32a8cb6)
を参照した。これらのソース、生成クラスや実行バイナリは同梱しない。
制御フレームの読み書きにはProtobuf Java Liteを使う。利用条件は[NOTICE](../NOTICE)に記載している。

## NFC

[HCE](https://developer.android.com/develop/connectivity/nfc/hce) のカテゴリotherを使用する。
LocalSendで待機中のアプリが前面にあり、端末がロック解除されているときだけ応答する。
転送タブでファイルとLocalSendを選択するとReader Modeに切り替わる。この間も両方式の受信要求は扱う。
送信側はReader ModeのIsoDepで `00 A4 04 00 0A F0 59 41 4A 55 44 52 4F 50 01 00`
を送る。応答は版1、IPv4の4バイト、TCPポートの2バイト、証明書指紋の32バイト、
成功ステータス `90 00`。ポートはビッグエンディアン。LAN登録時に同じ指紋を要求する。
NFCにはファイル名・本文・トークン・秘密鍵を流さない。Quick Shareの非公開機能は使わない。
