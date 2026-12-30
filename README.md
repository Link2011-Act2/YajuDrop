# YajuDrop

ファイルを選んで表紙を決めると、そのファイルを内蔵画像のPNGに格納して送ります。
YajuDropで受け取ると元のファイルに戻ります。複数選択にも対応します。

**内部検証版 0.1.0-IntDev（MUR）** ・ Android 10〜17（API 29〜37）・ `jp.linkserver.yajudrop`

## 使い方

- **受信**　YajuDropを開くと、Nearby、LocalSend、Quick Shareで同時に受信を待ちます。
  変換・履歴・設定を見ているときも、送信元を確認して「受信」または「拒否」を選べます。
  端末名の下の表示をタップすると、方式ごとの待機状態が分かります。
- **送信**　「転送」でファイルを選ぶと、Nearby、LocalSend、Quick Shareで送信先を探します。
  表紙を選び、送りたい端末をタップします。
  複数のファイルを選んだ場合は「選択したファイルを確認」から不要なファイルを外せます。
- **変換**　「PNGに変換」でファイルを格納し、「元に戻す」で1枚のPNGから取り出します。
  通信は不要です。共有するときはファイルをそのまま送ってください。画像編集やSNSで
  再圧縮されると、格納したデータが失われる場合があります。
- **履歴**　保存したファイルをタップして開いたり、再共有したりできます。履歴を消去してもファイルは残ります。
- **設定**　端末名、表紙、転送したPNGの保存、履歴、テーマ、動きの軽減を変更できます。

| 保存するもの | 保存先 |
|---|---|
| 変換したPNG、設定で保存を選んだ転送用PNG | `Download/YajuDrop/` |
| 受信・復元した元ファイル | `Download/` |

複数ファイルは自動で展開し、同名のファイルには別名を付けます。既存ファイルは移動せず、履歴は保存時のURIを利用します。
受信時に両方を保存する空き容量がない場合は元ファイルを優先します。

「設定」→「転送」→「臭み消しモード」をオンにすると、YajuDrop以外には元ファイルを直接送ります。
「クリップボードから貼り付け」で選んだ単独の文章は、YajuDrop同士ではPNGに格納して受信後にコピーできます。
本文は履歴には残りません。通常のテキストファイルはファイルとして扱います。
外部への直接送信ではLocalSendは16 KiB、Quick Shareは32 KiBまでメッセージ形式で、それ以上はUTF-8のテキストファイルで送ります。

### 通信方式

YajuDrop同士の送信先には **YajuDrop Nearby** または **YajuDrop LocalSend** と表示します。
標準の共有アプリは **Quick Share** または **LocalSend** と表示します。
LocalSendで送れる相手にはIPアドレスとポートも表示します。
同じYajuDropを両方式で識別できた場合は一覧に1件だけ表示します。
両端末が速度比較に対応していれば、送信開始時に少量のデータを送って応答の早い方を選びます。
経路の比較は最長0.4秒です。送信先に接続して承認を済ませると、PNGへの変換が始まります。拒否された場合は変換しません。
接続できなかった場合は、送信依頼がまだ相手に届いていないと分かるときだけ別の方式を試します。
拒否された場合や転送が途中で切れた場合は、自動で送り直しません。
共通のLANがなくてもYajuDrop同士はNearbyで、標準の共有画面とはQuick Shareで送れます。

手動で選ぶには「設定」→「転送」→「送信方法を自動で選ぶ」をオフにします。
ファイルを選んだ後に送信方式の切り替えボタンが表示されます。受信は利用できるすべての方式で待機します。

**LocalSend** は同じLAN内で使います。標準ポートは53317、マルチキャストは
224.0.0.167です。自動検出できない場合は送信先のIPv4アドレスとポートを指定できます。
受信側で端末名の下の表示をタップすると、アドレスとポート、端末IDを確認できます。
[LocalSend v2.2](https://github.com/localsend/protocol) のHTTPSアップロード方式に対応します。
初期設定では標準クライアントにPNGが届きます。標準クライアントから受け取った通常ファイルも
一度PNGに格納・抽出して保存します。有効なYajuDrop PNGは直接復元します。

**Nearby** はYajuDrop同士の通信です。両方の端末でBluetoothをオンにしてアプリを開き、
送信先を選んで両画面の4桁の番号を照合します。両方で承認後、対応端末ではWi-Fi Directを使います。
Wi-Fiを使えない場合はBluetoothで転送するため、大きなファイルには時間がかかります。
[OpenYJTNPの仕様](docs/Architecture.md#openyjtnp)を参照してください。

**Quick Share** はAndroid標準の
[Quick Share](https://support.google.com/android/answer/15728591?hl=ja)との送受信に使います。
Google Play開発者サービスが必要です。

1. 両端末でBluetoothとWi-Fiをオンにします。同じWi-Fiに接続する必要はありません。
2. 送信する場合は、相手の端末でQuick Shareの「受信」を開きます。
   YajuDropでファイルと表紙を選び、送信先の一覧でQuick Shareを使う相手を選びます。
   初期設定では相手にPNGが1枚届きます。
3. 受信する場合はYajuDropを前面に置き、相手の共有画面でYajuDropの端末名を選びます。
   格納済みのPNGは直接復元し、通常ファイルは選択中の表紙に一度格納してから復元します。
   複数ファイルの受信確認では、ファイル名の一覧を展開できます。
4. どちらの向きでも、両端末の4桁の番号が一致することを確認して承認します。
   心当たりのない要求や番号が異なる要求は拒否してください。

アプリを開いている間は付近の人にも端末名が表示されます。
通信経路はGoogle Play開発者サービスと相手の端末が選びます。転送時にWi-Fiが一時的に
切り替わったり、Bluetoothのまま転送が続いたりする場合があります。
同じ端末で標準Quick Shareの受信画面も開くと、接続先が競合することがあります。
番号が表示されないときは、標準の受信画面を閉じてYajuDropを開き、送信側で再検索してください。
標準の送信画面では空のファイルが除外される場合があります。送信前に選択件数を確認してください。
ファイルの送受信が対象です。連絡先限定の検出、同一アカウントの自動承認、QRコード、
Wi-Fi設定の共有には対応していません。[仕組みと制約](docs/Architecture.md#quick-share)

**NFCで送信先を選ぶ**には、受信側でYajuDropを開き、送信側でファイルとLocalSendを選んで
端末をかざします。両方の端末をロック解除し、
NFCをオンにしてください。受信側にはHCE対応が必要です。通信には同じLANを使います。

## 権限

ファイルはAndroidのファイル選択画面から読み、MediaStoreへ保存します。
全ファイルへのアクセス権限は使いません。
一部の方式が利用できないときも、利用可能な方式では待機を続けます。
権限を許可しなくても、ファイルとPNGの相互変換は利用できます。

| 対象 | 用途 |
|---|---|
| Android 10〜12L | Nearby・Quick Shareの探索に位置情報、[ファイル転送にストレージの読み取り](https://developers.google.com/nearby/connections/android/get-started) |
| Android 12以降 | Nearby・Quick ShareのBluetoothスキャン・接続・広告 |
| Android 13以降 | Nearby・Quick ShareのWi-Fiデバイス、転送状況の通知 |
| Android 17以降 | ローカルネットワークへのアクセス（「付近のデバイス」） |
| 全対応バージョン | LAN通信、Wi-Fi状態・マルチキャスト、フォアグラウンド処理と処理中のスリープ抑制 |
| NFC対応端末 | タッチでの端末識別 |

## ビルド・インストール

JDK 21または25、Android SDK Platform 37.0、Build Tools 36.0.0、最新のSDKコマンドラインツールを用意します。
Android Studioでルートを開くか、`JAVA_HOME` と `ANDROID_HOME` を設定します。
SDKの場所は未追跡の `local.properties` の `sdk.dir` でも指定できます。
初回はGoogle Maven、Maven Central、Gradle Plugin Portal、JitPackへの接続が必要です。

```sh
sdkmanager "platforms;android-37.0" "build-tools;36.0.0"
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Windows PowerShellでは `./gradlew` を `.\gradlew.bat` に置き換えます。
`:app:assembleRelease` は未署名APKを作ります。配布用署名鍵は含みません。

Gradle 9.6.0、AGP 9.4.1、Compose Compiler 2.2.10、Compose 1.12.0、
Material 3 1.5.0、play-services-nearby 19.3.0、Protobuf Java Lite 4.37.1、Coroutines 1.10.2、OkHttp 4.12.0を使用します。
バージョンと依存先の固定SHAは [Version Catalog](gradle/libs.versions.toml) にあります。

- [Project Pyrite](https://github.com/Link2011-Act2/Pyrite) のExpressiveテーマ、設定、About、バージョン詳細、予測型戻る遷移を利用します。
- [Trickuild](https://github.com/Link2011-Act2/Trickuild) の実装モジュールをJitPackから解決し、
  ビルド番号とコードネームを生成します。Personality Rouletteは無効です。

## 仕様と制約

- [OpenYJTP 1](docs/OpenYJTP.md) はPNGの私用チャンクに目録と分割データを保存します。
  各チャンクのCRC-32とファイルのSHA-256を照合します。**PNG自体は暗号化されません。**
  画像を入手した人はファイルを取り出せます。初回のLAN接続では相手と端末IDを確認してください。
- 1回につき最大256ファイル。複数の場合のみ内部で無圧縮ZIPを使い、自動展開します。
  単独のZIPはそのまま保存します。フォルダー階層の転送は対象外です。
- 作業中は入力のコピーやPNG、展開先、保存先に空き容量が必要です。
  保存先の制約に合わせて長い名前や使用できない文字を調整します。
- LANはプライベートIPv4・HTTPSの送受信が対象です。平文HTTP、ブラウザ共有、
  リバースダウンロードには対応していません。VPN・端末分離・ファイアウォールで接続できない場合があります。
- アプリがバックグラウンドに移ると、新しい受信の待機を停止します。開くと自動で再開します。
  転送・変換は一度に1件です。開始済みの処理には通知から戻れます。
  OSによるプロセス終了や切断後の途中再開には対応していません。最初から送信し直してください。
- [通信と状態管理](docs/Architecture.md) ・ [試験手順](docs/Testing.md)

## 権利と配布

本体の公開ライセンスは未決定です。[LICENSE](LICENSE) と [NOTICE](NOTICE) を参照してください。
[提供画像7枚](docs/Presets.md) の再配布条件は未確認です。公開やAPK配布の前に権利確認が必要です。
