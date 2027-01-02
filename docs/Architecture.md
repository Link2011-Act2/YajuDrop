# 実装の構成

アプリはGradleの `:app` だけでビルドできる。PNG処理とHTTPSプロトコルの本体は
Android APIから分離し、JVM上でもファイルとソケットを使って試験する。

| パッケージ | 責務 |
|---|---|
| `container` | [OpenINMU（Open Image-Nested Multi-file Unit）](OpenINMU.md)のPNG構文、目録、分割ストリーム、無圧縮ZIP、整合性検証 |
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
- LocalSendやQuick Shareで受け取った通常ファイルは、PNGに変換せず直接保存する。
  格納済みPNGだけを元の順序で展開し、通常ファイルの有無を履歴の `originalOnWire` に残す。
  クリップボードのメッセージはコピー用に表示する。
- 受信・復元した元ファイルは `Download/YajuDrop/` に保存する。
  「受信した男優も保存」は初期状態でオフ。オンの場合だけ受信した格納済みPNGも
  `Download/YajuDrop/Encoded/` にそのままコピーし、SHA-256を照合して元ファイルと一括公開する。
  送信時のPNGは一時領域で処理する。変換タブで作成したPNGは設定にかかわらず保存する。
- 複数選択時は6件ずつコラージュを表示する。先頭ページは転送・変換時にも使い、
  残りは選択画面でページを表示するときに読み込む。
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
  履歴は直近100件。起動時の読み込みはバックグラウンドで行い、追記・消去と順番に処理する。
  履歴を消去しても保存したファイルは削除しない。

ユーザー操作から開始する[フォアグラウンドサービス](https://developer.android.com/develop/background-work/services/fgs/service-types)
を採用した。端末間転送は `connectedDevice`、単独変換は `dataSync`。
接続相手の承認や双方向のソケットを扱い、同じ処理系でネットワークを使わない変換も
実行するため、[UIDT Job](https://developer.android.com/develop/background-work/background-tasks/uidt) は使っていない。
Android 15以降の[時間制限](https://developer.android.com/develop/background-work/services/fgs/timeout)には
`onTimeout` で応答する。バックグラウンドでの完了・失敗は通知で知らせる。
OSによるプロセス終了後の自動再送は行わない。

## 受信待機

Activityの再開時に方式ごとの権限を確認し、`NetworkHub` がLocalSend、Nearby、Quick Shareの受信を並行して開始する。
送信方式は自動で選ぶ。ファイルを選ぶと利用可能な方式で探索し、見つかった端末をまとめて表示する。
テストではメモリ上で送信方式を指定できる。この指定は設定に保存しない。
画面移動やActivityの再生成でも受信待機を維持する。
Wi-Fiの変更時はLAN側だけ、端末名の変更時は有効な全方式を更新する。古い接続の通知は方式別の世代番号で除外する。
最初に届いた要求だけを共通の承認画面に出す。受信・保存・履歴には実際に要求が届いた方式を使う。
Quick Shareは制御用の接続だけでもWi-Fiを切り替えることがあるため、LocalSendの依頼が
先に届いたら、確認中からQuick Shareの待機を一時停止する。拒否・取り消し・時間切れの場合は確認終了時に、
承認した場合は転送終了時に、前面で引き続き有効なら待機を再開する。
利用者が確認した受信要求と現在の要求が一致した場合だけ承認する。受信前のファイル選択は保持する。
処理中の新規要求は断り、処理後は自動的に次の要求を受け付ける。
受信したメッセージをコピーするか結果画面を閉じるまで、次の受信確認の表示を保留する。
保留中も相手の取り消しや通常の時間制限は有効。
バックグラウンド移行時に承認前の要求を断り、探索と広告を停止する。
送信準備中や経路の比較中は、切り替えの可能性があるLocalSendとNearbyの両方を維持する。
経路確定後にバックグラウンドへ移る場合は転送中の接続だけを残す。LANの受信は既存のアップロードと中断に限る。

## 送信先の統合

LocalSendの `deviceModel` が `YajuDrop` の場合は専用アイコンを表示する。
YajuDropは前面での待機中、端末名と乱数を含む端末情報を作る。
その標準Base64文字列のSHA-256先頭16バイトをパディングなしBase64URLに変換し、
LocalSendの任意フィールド `yajuSession` に含める。端末名の変更や待機の終了時に更新する。
自動選択時はこの値が一致したYajuDropを一つにまとめ、LocalSend、Nearby、Quick Shareの順に優先する。
LocalSendではアドレスも表示する。LANが切断された場合や、25秒ごとの広告が60秒以上届かず
次の定期確認を迎えた場合は、残っている候補を表示する。名前だけでは統合しない。
これらの情報は表示と経路選択のヒントに限り、証明書やPINの照合には使用しない。
### 経路の比較と接続失敗時の切り替え

自動選択でセッション情報のあるYajuDropのLAN候補を選ぶと、送信依頼を出すまで
OpenYJTNPの探索を継続する。既存のBLEスキャンを共有し、タップ後に届く広告も使う。
セッションIDが同一で、端末名が完全一致または広告用の短縮名と一致する候補が1件の場合に限る。
接続後もTLS上で相手のIDと名前を確認し、暗証番号を表示する。

- 格納後256 KiB以上でLAN側が `yajuProbe: 1` に対応する場合は、証明書を固定したHTTPSで
  `POST /api/localsend/v2/yaju-probe` に24 KiBを送る。応答の `ack` と `session` を照合する。
  LAN確認の先行時間は格納後8 MiB未満で320 ms、8 MiB以上で180 ms、96 MiB以上で60 ms。
  その後はBLE接続と認証も並行する。初回測定だけで保守的に見てもDirectが有利なら、追加測定中にBLE接続を始める。
  LANの確認が早く終われば、必要な場合だけBLEに接続する。Directに対応した同一相手の
  認証が先に済めば、保留中のLAN確認を取り消せる。時間経過だけでLANを失敗扱いにしない。
  通信障害で失敗したらLANには再接続せず、後から届く候補を最大4秒待つ。
  LAN要求開始時にBLE側の送信を禁止する。接続途中のL2CAPソケットはOSの接続枠が残るのを避けるため、
  LAN送信と並行して接続完了後にTLSを開始せず閉じる。既存の接続期限（5.5秒）、LAN送信終了、
  キャンセルのいずれかが先ならその時点で閉じる。
  小容量とプローブ非対応の相手には直接LAN送信を試す。
- 格納後8 MiB以上で同一相手のBLE広告が届き、送信側がDirect対応なら、最初の測定で
  `stage=2` を指定する。旧版は通常の応答を返す。対応する受信側は最初の16 KiBを除く
  読み取り時間を返し、Directが利用可能な場合だけ追加の測定サイズを通知する。
  送信側は書き込み速度を上限にし、TLS確立時間と往復遅延を帯域の計算から外す。
  旧版は応答時間から求めた速度に8倍の余裕を取る。
- 経路の優劣が変わり得る場合に限り、同一のクライアント証明書付きTLS接続で
  `POST /api/localsend/v2/yaju-burst` を1回だけ許可する。192 KiBを最大350 msで測り、
  最初の24 KiBを除く。受信側の継続待ちも時間と長さを制限する。
  追加測定のタイムアウトで既に確認できたLAN到達性を取り消さない。
- LANの測定後、BLEの認証待ちは、予測誤差を見込んでも短縮できる時間を上限とし、
  最長でも1.8秒で切り上げる。承認前はBLEの対応情報と自端末の利用可能な
  チャンネルを参照し、5 GHzと2.4 GHzの転送時間を成立見込みで加重平均する。
  非DFSの5 GHz候補が空なら、接続中のAPの非DFSチャンネルがDirect参加用に許可されている場合だけ
  その周波数を予測の手掛かりにする。グループ作成の可否はOSが決める。
  PNG格納と重なる既知の表示時間を接続時間から引き、失敗リスクを加える。
  予測差が小さいときはLANを維持する。相手のチャンネル一覧を交換するのは承認後だけ。
- 送信側は端末識別子を記録せず、APの周波数帯と双方の対応状況で匿名集計する。
  Directの接続時間、実際の帯域、受領応答までの転送時間から求めた速度、接続試行の
  全候補失敗をプロセス内に最大48件保持する。24時間で失効し、時間の経過で重みを減らす。
  拒否や中断は記録しない。速度は8 MiB以上かつ100 ms以上の転送から学習する。
- BLE側は本人確認に必要な情報だけを交換し、送信経路が決まるまでファイル紹介を送らない。
  Wi-Fi Directの接続は承認後に開始する。旧版の24 KiB測定には引き続き応答し、
  認証直後と測定応答後の受信待ちはともに15秒とする。承認待ち中も切断を監視する。
  拒否した場合は返答が届くよう、送信側による切断を最大800 ms待つ。

自動選択でOpenYJTNPを先に選んで接続先が消えた場合や、Bluetoothソケットを開けない場合は、
同じセッションのLAN候補を最長900 ms探す。候補が一意で名前も一致する場合に限り、
証明書を固定したプローブで最長1.5秒かけてセッションを確認し、LANから一度だけ送信する。
TLS認証失敗、受信拒否、要求送信後の切断ではこの切り替えを行わない。

Directでの受信中にBLE制御接続が切れたら、データ用の読み取りを打ち切る。
転送開始後は別の経路でやり直さない。自分が作成したOpenYJTNPのグループ名を
転送中だけ記録し、異常終了後の起動時には、グループ名が一致し、現在も自分が
所有者で、接続中の参加端末がない場合に限りそのグループを解放する。

LANの送信依頼でHTTPヘッダーの書き込みを開始した後は経路を切り替えない。
拒否・証明書不一致・識別情報不一致・キャンセル・送達不明時にも再送しない。
純正LocalSendとQuick Shareには専用の測定データを送らない。

作業領域へのコピー時にサイズとハッシュを確定し、内蔵表紙、メタデータ、分割チャンク、
複数ファイルの非圧縮ZIPのヘッダーとディレクトリから格納後のバイト数を算出する。
接続後はまずこのサイズと生成名で承認を求める。NearbyとQuick Shareは送信先の選択で送信側の意思を確定し、
進捗画面に照合用PINを表示する。受信側が承認した後、
LocalSendはアップロード許可を得た後だけ格納を開始する。実サイズが異なる場合は送信を中止する。
Nearbyでは格納とWi-Fi Direct接続を並行し、両方の完了後に本文を送る。
オフライン変換には接続も承認も要求しない。

## LocalSend

[プロトコルv2.2](https://github.com/localsend/protocol) と
[公式v2実装](https://github.com/localsend/localsend/blob/0ec50e5829e8cdb3e8b53379b25edccbdb42f47d/packages/core/src/http/server/v2.rs)
を参照。外部へ直接送る単独のテキストは[公式の上限](https://github.com/localsend/localsend/blob/main/app/lib/util/message_preview.dart)
に従い16 KiBまで `text/plain` の `preview` に本文を入れる。HTTP 204で完了する場合とアップロード要求の両方に対応する。
YajuDrop同士ではPNG内の単一エントリに `application/vnd.yajudrop.clipboard+utf8` を設定し、
検証後にコピーできる。履歴に本文を記録しない。
UDP 224.0.0.167:53317へ通知し、登録が失敗した場合はUDPで応答する。
TCPは利用中のローカルIPv4アドレスにバインドし、53317が使用中なら空きポートを通知する。
[ネットワークごとの通知](https://developer.android.com/reference/android/net/ConnectivityManager.NetworkCallback)
から利用可能なLANを追跡し、Wi-Fiを優先する。VPNが既定でもトンネルのアドレスは広告しない。
携帯回線単独、Wi-Fi Directの一時グループ、OSが通信をブロックした回線は対象外。
VPNがLANアクセスを禁止している場合は、その制限に従う。
通常はUDPと送信側のHTTPSを[同じネットワーク](https://developer.android.com/reference/android/net/Network)に固定し、
Quick Shareで一時的に接続が変わっても別の回線へ探索や送信が流れないようにする。
VPNが明示的な回線指定を拒否した場合、HTTPSはOSの経路選択に従う。
この場合、VPNの出口が受信先として登録されないように、探索にはLAN上のUDPで応答する。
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

## OpenYJTNP

通信形式と親機の選択手順は [OpenYJTNP 仕様書](OpenYJTNP.md) に記載している。

**Open YaJusenpai TraNsfer Protocol** はYajuDrop同士の独自転送プロトコル。
画面上の方式名はNearby、実装は `OpenYjtnpTransport`。PNGコンテナのOpenINMUとは役割が異なる。
Google Play開発者サービスを経由せず、Android 10以降の
[BLE L2CAP CoC](https://developer.android.com/reference/android/bluetooth/BluetoothAdapter#listenUsingInsecureL2capChannel())
を直接使う。両端末にBLE広告とL2CAPの対応が必要。
ソケットの接続開始後1.5秒以内に接続自体が失敗した場合だけ、180 ms後に1回再試行する。
TLS開始後の自動再接続は行わない。

1. 接続可能な広告のサービスデータに動的PSMを1バイト、セッションIDの先頭9バイトを格納。
   スキャン応答ではサービスUUIDの下位56ビットで残り7バイトを、サービスデータで端末名のUTF-8先頭13バイト以内を伝える。コードポイント途中で切らない。
   拡張広告対応端末では別の非接続広告で同じIDとUTF-8の端末名（最大96バイト）を通知する。
   IDと短縮名が一致した場合だけ表示名を更新する。接続先とPSMは従来の広告から取得し、
   追加情報を待たずに接続できる。暗号化後にIDと選択時の表示名を再確認する。
   拡張広告のサービスUUIDは `f422c519-e47a-4ae8-9044-9c67657ba702`。
   サービスデータはID 16バイト、通番（上位ビットは指を離した印）、角度（0.01度単位、65535は操作なし）、
   解放時刻（Unixミリ秒を24000で割った余り）、端末名の順。数値3項目は各16ビットのビッグエンディアン。
   ロゴ表示中は近くの端末の操作を受けるため探索を継続する。角度は表示だけに使用し、
   操作のないときは24秒周期で回転する。拡張広告が届かない場合も転送と端末内の回転は独立して動く。
2. OSのペアリングを要求しないL2CAP上でTLS 1.3の相互証明書認証を行う。
   両者が自己署名・有効期限と秘密鍵の所持を検証する。これだけで相手の身元は確定しない。
   送信側、受信側の順の証明書SHA-256（大文字16進ASCII）を連結してDとする。
   送信側が32バイト乱数Aを選び、SHA-256(D || A)を送る。受信側は32バイト乱数Bを返し、
   Aの開示後に先の値と照合する。両者ともSHA-256(`YajuDrop-BLE-1` || D || A || B)を
   `Endpoint.pin` で4桁に変換する。双方が承認するまでPNG本体とWi-Fi認証情報を送らない。
3. 以降の制御メッセージはビッグエンディアンの2バイト長と本文。受信側はセッションID、
   Wi-Fi能力、端末名を空白区切りで返す。送信側は必要なら速度測定を経て、PNGサイズ、
   生成名と同形式の端末情報を提示する。承認は1、拒否は0の1バイト。拒否や切断で終了する。
4. 格納後に256 KiB以上で双方がWi-Fi Directに対応する場合、PIN確認中に既存のグループが
   なければ短い探索でP2Pを起動する。探索は開始後すぐに停止し、制御用のChannelを
   セッション終了まで保持する。受信側の承認後にBLE上でチャンネルとグループを交渉し、
   Wi-Fi Direct上のTLS接続で証明書指紋と使い切りチケットを照合する。5 GHzの確立失敗時は
   2.4 GHzを試す。双方がAndroid 14以降の場合、APへの接続中も参加候補を交換する。
   レーダー検査で待ち時間が長くなる5260～5720 MHzは自動選択から除く。
   承認後に明示的に交渉した場合は5500～5720 MHzの共通候補も試せる。
   接続中のAPと同じ非DFSの5 GHz周波数が候補にあれば、非DFS候補をその周波数に絞る。
   現在の参加候補に非DFSの5 GHzがなければ、承認後の交換に限り
   Androidが現在の地域で参加を許可するチャンネルも調べる。グループを作成できるかはOSが決める。
   共通候補があれば、最初の試行が失敗したときに作成側を交代する。
   共通候補を交渉していない場合は固定周波数で作成できなければ150 ms後に5 GHzの自動選択を試す。
   5 GHzのグループ情報を受け取るまで1秒以上かかった場合、作成中のチャンネル切り替えで
   周波数情報が古くなることがある。この場合だけ参加時に周波数を固定せず、交渉済みの
   グループ名とパスフレーズで探索する。参加後もグループ名・役割・対応帯域・TLSを検証する。
   参加側は今回の接続で `CONNECTING` から `FAILED` への変化を観測したら待ちを打ち切る。
   5 GHzのグループ未形成時の待ちは参加側1.8秒、作成側2.4秒。形成後はIP取得の猶予を残す。
   データ送信前に双方で経路を断念した場合に限りBLE上のTLSで送る。
   受信側は申告サイズまでストリーム保存し、BLEで受領を通知する。通知が送信キューに残ったまま
   切断しないよう、送信側からの切断を最長1.5秒待つ。PNGの完全検証と最終保存は
   共通処理が担当する。データ転送開始後は他経路で再送しない。

## Quick Share

Quick Shareは常に独立版を優先する。独立版の起動や待機中の広告・探索に失敗し、
Google Play開発者サービスを利用できるときは、独立版を閉じてGMS版に切り替える。
選択済みの転送や承認中の依頼を別方式で自動再送しない。

### 独立版（試験中）

`transfer/quickshare/independent` の `IndependentTransport` はメインプロセスで動作する。
Googleのクライアントを呼ばず、既存の `RadioTransport`、`Incoming`、`ShareProtocol`、
PIN表示、承認後のPNG生成、保存処理を利用する。

- 同じネットワークではAndroid NSDによるmDNS探索とTCPを使う。近距離ではBLEの
  Fast Initiation、FEF3広告とGATT、Bluetooth Classicの端末名探索とRFCOMM接続を使う。
  独立版の受信側はBluetoothのシステム名を変更せず、GATTとBLE L2CAPで待ち受ける。
  同じ端末で複数の共有アプリが同じGATTサービスを登録すると、送信側が読み取り先を特定できない場合がある。
  L2CAPが使える場合はアプリごとに割り当てられたPSMを広告に含め、端末情報の照会とデータ接続を受け付ける。
  拡張広告に対応した端末では端末情報も直接送る。従来の短い広告とGATTも維持する。
  拡張広告を受信できる端末では、同一アドレスからの短い広告と端末情報を含む広告を区別する。
  短時間に送信先の一覧を開き直した場合は、Androidのスキャン頻度制限を避けるため
  2.5秒以内ならスキャナーだけを再利用する。前回の候補やGATTの読み取り結果は引き継がない。
  Bluetoothの候補を選んだ時点でLANの宛先が未確定なら、接続前に最大3.5秒間だけ再探索する。
  探索中に開始した同じサービスの名前解決は、端末の選択後も結果を共有する。
  エンドポイントIDと端末情報の両方が一致した場合に限り、LANの接続を先に試みる。
  同一端末で複数のFEF3サービスを検出した場合、選択した広告との一致を接続前に確認する。
  純正側が送信元の場合、接続先の選択は純正側が行うため、同居する純正の受信画面に届くことがある。
- UKEY2（P-256/SHA-512）の認証値から照合番号を生成する。最初の経路は
  SecureMessage（AES-256-CBC、HMAC-SHA256）で保護し、方向ごとに連番を検証する。
  公開名と広告は本人確認に使わない。連絡先限定の共有や自動承認には対応しない。
- 同一LAN上で8 MiB以上のファイルを転送するとき、承認後に接続中の相手に対して
  [TDLS](https://developer.android.com/reference/android/net/wifi/WifiManager#setTdlsEnabled(java.net.InetAddress,%20boolean))
  を要求する。OSが直接通信を確立しない場合も同じTCP接続と暗号化を維持する。終了時に解除を要求する。
- Bluetoothからの切り替えでは、双方が5 GHzに対応するときに独立版は5 GHzのグループ作成を優先する。
  接続中のAPと同じ周波数を優先し、相手が通知した参加可能な周波数とAndroidの
  [グループ作成候補](https://developer.android.com/reference/android/net/wifi/WifiManager#getUsableChannels(int,%20int))
  も照合する。候補が空でもAPと同じ周波数で作成できる場合があり、成否はAndroidに従う。
  独立版がグループを作るときは、DFSのレーダー検査で参加待ちの期限を超えることがあるため、
  5260～5720 MHzを候補から外す。Androidが周波数を自動選択した場合も、接続情報を送る前に
  実際の周波数を確認する。相手が作成したグループへの参加にはこの除外を適用しない。
  相手がグループを作成でき、相手のAPの周波数が自端末の作成候補か参加候補にあれば、
  相手の参加候補から外れていても、他に共通の5 GHz候補がないときに限りその周波数を試す。
  利用できるAPの周波数も作成候補も
  ない場合は5 GHzの作成要求を省く。候補を取得できない機種では
  Androidの自動選択を使う。作成担当を交代するときにも参加候補を交換し、Androidが選び直した
  5 GHzの周波数が相手の候補から外れていれば接続情報を送らずに別の経路を試す。
  作成できず相手に5 GHzのAP接続とグループ作成能力がある場合は、接続情報を送る前に
  [UPGRADE_PATH_REQUEST](https://github.com/google/nearby/blob/b46d324467981d89ec4fe2b0d680614c0778dbe0/connections/implementation/bwu_manager.cc)
  で相手に作成を依頼する。YajuDrop同士では依頼の直後に承認を送り、送信側がグループを作成する。
  標準Quick Shareは依頼を受け取ると作成を始めるため、経路が決まってから承認を送る。
  これにより切り替え中にBluetoothでファイル送信が始まるのを防ぐ。依頼に応答がない場合は2.4 GHzに戻す。
  接続情報の送信後は別のグループを再提案しない。
  グループ作成側はWi-Fi DirectのIPv4と、利用できる場合は同じインターフェースの
  IPv6リンクローカルアドレスで同一ポートを開く。待受を開始したアドレスだけを
  [WifiDirectCredentials](https://github.com/google/nearby/blob/main/connections/implementation/proto/offline_wire_formats.proto)
  に含め、先に届いた接続で端末IDを確認する。
  グループに参加するときは相手から通知された[周波数](https://developer.android.com/reference/android/net/wifi/p2p/WifiP2pConfig.Builder#setGroupOperatingFrequency(int))
  を先に探索する。周波数が不明な場合や参加できなかった場合は、残り時間で全帯域を探索する。
  グループ作成直後に端末が周波数を変更しても、Androidが変更前の値を返す場合がある。
  5 GHzグループの作成期限は通常2.4秒とし、自端末の作成候補か相手の参加候補にないAPの周波数を
  試す場合だけ1秒に短縮する。これは同一周波数で短時間に作成できる場合を優先するための
  アプリ側の目安で、周波数変更を検出できる保証はない。期限を過ぎたグループは接続情報を
  送る前に解放する。期限には作成要求の応答待ちを含め、形成後のIP取得は別に待つ。
  切り替えに合意した後は、GATTを解放する前に旧BLEソケットの
  [切断通知](https://github.com/google/nearby/blob/b46d324467981d89ec4fe2b0d680614c0778dbe0/proto/mediums/ble_frames.proto)
  を送る。
  Wi-Fi Directの接続情報は暗号化した制御経路で交換し、Androidが返すグループ内の
  アドレスを使う。独立版がグループを作る場合は切り替え後もSecureMessageを使う。
  純正側が作るグループでリンク層の暗号化を使う設定が交渉された場合は、
  Wi-Fi Directの暗号化で保護し、データをSecureMessageで二重に包まない。
  接続失敗後もAndroidが前のグループを返す場合は、接続状態が失敗でグループが未形成のときだけ
  古い情報を無視して次の接続を試す。転送中断後の再送は新しい接続で先頭から行う。
- ファイルは承認したID・サイズ・オフセットと照合し、アプリの作業領域に番号で格納する。
  受信中にSHA-256とCRCを計算する。通常のファイルには送信元ハッシュが付くとは限らない。
  OpenINMUの復元時は従来どおり格納済みのハッシュと比較する。

通信形式はGoogleの[Nearby Connections](https://github.com/google/nearby/tree/b46d324467981d89ec4fe2b0d680614c0778dbe0/connections/implementation)
と[UKEY2](https://github.com/google/ukey2/tree/428e5c534a0fbd45fcfa1914f402b7cfd5c872f5)
（ともにApache-2.0）、[NearDropのプロトコル資料](https://github.com/grishka/NearDrop/blob/add655c6c5a40b9ba03c0329b598f2817185f5a9/PROTOCOL.md)
（Unlicense）を参照した。[Bada](https://github.com/kyujin-cho/Bada/tree/a7124af6319d116f7b2563e9e1a7276e87aa92c7)
（GPL-3.0-or-later）はAndroidの探索、GATTの識別子、経路切り替え時の相互運用条件を照合するために参照した。
外部プロジェクトのコードや生成物は取り込まず、Androidの暗号APIと既存のProtobuf Java Liteを使用する。

### Google Play開発者サービス版

Google Play開発者サービスの公開
[Connections API](https://developers.google.com/nearby/connections/overview) を使い、
その上で[共有プロトコル](https://github.com/google/nearby/blob/6b32ce8a7484d7f1f9fb9625576287e04f4b7179/sharing/proto/wire_format.proto)
のファイル送受信に必要な範囲を実装している。標準アプリを開く共有インテントや非公開APIには依存しない。
Googleがサードパーティー向けに互換性を保証している機能ではない。

### 待機と通信経路

- `QuickShareTransport` は `:quickshare` のサービスにバインドし、`NearbySharing` を扱う。
  Google Play開発者サービス版・独立版ともに、YajuDropの拡張付き広告から同じセッション識別子を取得する。
  Quick Shareが待機できない場合でもLocalSendとOpenYJTNPは独立して動作する。
  AIDLで渡すのは識別子、
  ファイル情報、ユーザーの判断、進捗に限る。作業ディレクトリはアプリが発行したUUIDから解決する。
  Quick Shareでは公開名のある端末を対象にする。
  端末名は相手が指定した表示情報として扱い、接続の承認には毎回番号の照合を必要とする。
- 前面ではAndroidのBLEスキャンを[Fast Initiation](https://github.com/google/nearby/blob/6b32ce8a7484d7f1f9fb9625576287e04f4b7179/sharing/internal/api/fast_init_ble_beacon.h)
  のサービスデータ（FE2C、モデルID FC128E）に限定して併用する。標準サービスと広告の登録先が
  競合する場合に備え、送信画面を開いた合図の2.8秒後に、接続中でなければ受信広告を再登録する。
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

### セッションと承認

1. バイナリの端末情報を交換し、Connectionsで暗号化接続を確立する。UKEY2と暗号化、
   完全性検証はGoogle Play開発者サービスが処理する。公開された
   [ConnectionInfo](https://developers.google.com/android/reference/com/google/android/gms/nearby/connection/ConnectionInfo)
   の認証トークンから[共有セッション](https://github.com/google/nearby/blob/6b32ce8a7484d7f1f9fb9625576287e04f4b7179/sharing/share_session.cc)
   と同じ4桁の番号を計算する。トークンや番号は履歴に記録しない。
2. 暗号化されたBYTESでV1の制御フレームを交換する。連絡先証明書を持たない公開共有なので
   `PAIRED_KEY_RESULT` は `UNABLE` を返す。本人確認を省略する経路は持たない。
3. 送信時は作業領域で予定サイズのファイルとFILEペイロードIDを確保し、
   `INTRODUCTION` で生成名、サイズ、MIME、IDを提示する。受信側の承認後に同じファイルへ書き込む。
   受信側の承認が届いてから、Androidが高速化の開始に使う
   `PROGRESS_UPDATE.start_transfer` を送り、PNGをFILEで送信する。
   この制御フレームの進捗値は画面に使わない。
   臭み消しモードで外部へ送る場合は元ファイルごとにFILEを作る。単独の貼り付けテキストは
   32 KiBまで[TextMetadata](https://github.com/google/nearby/blob/main/sharing/proto/wire_format.proto)
   と同じIDのBYTESで送る。受信時も宣言済みのIDとサイズを確認し、本文と制御フレームを区別する。
4. 受信時は案内と送信側の承認が前後しても、案内の検証と受信側の判断を待つ。
   承認前のFILE、範囲外のファイル数・サイズ、不正な名前、未申告IDや重複を拒否する。
   制御フレームは最大32 KiB。単独のテキスト以外の非ファイル共有、再開要求、後続バッチは対象外。
5. 進捗は申告済みFILEのバイト数の合計から求める。読み取り可能な場合のみ専用の
   読み取りハンドルで先頭256バイトを確認する。ヘッダーのCRCを検査し、
   格納済みPNGのプリセットが判明した場合だけ対応する内蔵画像を表示する。
   全件のFILE到着、SUCCESSと長さの一致後、小さいファイルなどで表紙がまだ判明していなければ、
   コピー元の先頭を最大256バイト確認してから読み取り位置を戻す。受信URIから一時領域にコピーしながら
   SHA-256とCRC-32を計算する。受信（`TRANSFER`）、受信したファイルの読み込み（`READ`）、
   PNGの検証（`VERIFY`）で、通知と画面の見出し、進捗の集計を切り替える。
   受信時の着地演出中に読み込みが終われば、読み込み表示を省略する。
   受信済みの一時コピーを検証し、格納済みPNGの場合だけ抽出する。

ファイル以外のデータを受け取った場合や、転送停止・タイムアウト時には未完了の結果を公開しない。
中断時はペイロードをキャンセルし、接続と受信URIを解放する。接続の承認は60秒、
転送中は進捗のたびに120秒の待ち時間を更新する。Quick Shareの両実装で、YajuDropの生成名
（`YajuDrop-` と小文字の16進数8桁、拡張子 `.png`）の単一ファイルを受信する場合は、
最初のデータが届くまでサイズに応じて最大300秒の変換猶予を加える。転送全体の時間には上限を設けない。

### 転送中のタイムアウト

NearbyのBLE、Wi-Fi Directの書き込み監視、LocalSendのアップロードと受信監視も120秒とする。
Wi-Fi Directの読み取りは90秒。認証後、最初のデータを待つ間は従来どおり
PNGの変換猶予を加算し、最初の進捗で通常の時間に戻す。接続や承認には別の制限を使う。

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
端末のロックを解除し、アプリのホーム画面でファイルを選択せずLocalSendまたはNearbyで待機すると応答する。
転送タブでファイルを選択し、自動・LocalSend・Nearbyのいずれかで探索するとReader Modeに切り替わる。
送信側はReader ModeのIsoDepで `00 A4 04 00 0A F0 59 41 4A 55 44 52 4F 50 01 00`
を送る。応答は版2と方式フラグが各1バイト、受信側の証明書指紋32バイト、
以下の接続先（フラグの下位ビット順）、成功ステータス `90 00`。

- ビット0はLAN。IPv4の4バイトとTCPポートの2バイト（ビッグエンディアン）。
- ビット1はNearby。探索IDの16バイト。BLE広告から一致する端末を特定する。

送信側はかざした端末を宛先として転送を要求する。経路を切り替える場合もNFCで取得した
証明書指紋を照合する。受信側は通常の受信確認を表示し、承認後にのみファイルを転送する。
旧版のLAN応答（版1）も読み取れる。
