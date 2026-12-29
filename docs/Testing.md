# 試験手順

## ビルドと端末の準備

[開発環境](../README.md)を用意する。実機の検証はテスト用データだけで行う。
送受信の試験には参加者が管理する端末と信頼できるネットワークを使う。
複数のAndroid端末がある場合は `adb -s <serial>` で対象を指定する。

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

JVM試験はコンテナの往復、チャンクの破損、不正なZIPやパス、HTTPSでの転送・拒否・
中断、Nearbyの各ペイロードの配送順を検証する。HTMLレポートは
`app/build/reports/tests/testDebugUnitTest/index.html` と `app/build/reports/lint-results-debug.html` に出力される。

端末をプライベートIPv4のWi-Fiに接続し、Bluetoothと必要に応じて位置情報をオンにする。
YajuDropを開いて必要な権限と通知を許可し、端末名の下の表示から両方式での受信待機を確認する。
端末をロック解除したまま次を実行する。

```sh
adb shell am instrument -w -r -e class jp.linkserver.yajudrop.DeviceTest,jp.linkserver.yajudrop.ScreenTest,jp.linkserver.yajudrop.MotionScreenTest,jp.linkserver.yajudrop.ForegroundReceiverTest jp.linkserver.yajudrop.test/androidx.test.runner.AndroidJUnitRunner
```

`DeviceTest` は全表紙の画素・保存結果、失敗時の取り消し、Keystore、APKのアイコン、
PDFの表紙、動画のサムネイル、音声のアルバムアート、
Nearbyの広告中の探索開始・停止などを検査する。権限がない場合はNearby試験をスキップする。
終了件数に加えてステータスコード `-3` や `-4` の有無を確認する。
Compose試験では変換中のActivity再生成、抽出、画面間の移動と戻る操作に加え、
ボタンの変形と動きの軽減、全表紙の表示寸法、モザイク中の2つの画像と送受信時の移動量を検証する。
`ForegroundReceiverTest` はタブ・設定画面での待機継続、通信方式の連続切り替え、端末名の反映、
Nearbyの探索と待機の切り替えを検査する。同じ端末のLANアドレスへHTTPSでPNGを送り、
承認前に別アプリへ移動すると要求が破棄され、復帰すると次の要求を受けられることを確認する。
履歴での拒否、Nearbyの探索中のLAN着信、承認後のバックグラウンド受信、復元と選択済みファイルの維持も試験する。
テスト専用の `androidTest/assets` には、FFmpegの単色・無音ソースから生成した
青一色の動画と、赤一色の表紙を埋め込んだ無音のMP3を含める。アプリ本体には同梱しない。

### 大容量ファイル

端末の空きが7 GiB以上あるときに実行する。2 GiBを超える入力を生成し、
PNG化、実画像プレビュー、抽出、復元後のサイズとSHA-256を検査する。

```sh
adb shell am instrument -w -e class jp.linkserver.yajudrop.LargeContainerTest -e largeFile true jp.linkserver.yajudrop.test/androidx.test.runner.AndroidJUnitRunner
```

ZIP64を含める場合は空き容量を17 GiB以上確保し、上のコマンドに `-e zip64 true` を追加する。
4 GiBを超える疎ファイルと短いテキストを1枚に格納し、ZIP64のエントリサイズ、
中央ディレクトリの位置、2件の復元内容を検査する。いずれも端末内で生成して試験後に回収する。

## 公式LocalSendとの往復

1. [公式クライアント](https://github.com/localsend/localsend/releases) を別の端末で起動する。
   HTTPS、ポート53317、端末名 `YajuDrop-QA` に設定する。自動受信は無効にする。
   CLIなら空のテスト用ディレクトリで `localsend-cli --alias YajuDrop-QA --destination .` を実行する。
2. 以下の `<ip>` を相手のIPv4アドレスに置き換えて実行する。
   相手が標準ポート以外を使う場合は `-e receiverPort <相手のポート>` を追加する。
   マルチキャスト経由の探索を試すには `-e discovery true` を追加する。
   返信前に送信方式をNearbyに変更して両方式の待機を確認するには `-e dual true` を追加する。
   経路の都合で返信元が別のアドレスになる場合は `-e returnIP <送信元IPv4>` を指定する。

```sh
adb shell am instrument -w -e class jp.linkserver.yajudrop.InteropTest#exchangeWithOfficialClient -e receiverIP <ip> jp.linkserver.yajudrop.test/androidx.test.runner.AndroidJUnitRunner
```

3. 公式クライアントで、テスト端末からの `YajuDrop-xxxxxxxx.png` を受信する。
   表紙がMUR（190×175）で、通常の画像として開けることを確認する。再保存はしない。
4. YajuDropの送信完了後、130秒以内に同じPNGを送り返す。
   CLIでは受信を終了し、次のコマンドで試験前に端末情報から確認したアドレスとポートを使う。
   試験は送信元とファイル名を照合して受信し、復元された文字列をランダムな元データと比較する。

```sh
localsend-cli --alias YajuDrop-QA --port <port> send --to <AndroidのIPv4> <受信したPNG>
```

5. 別途、YajuDropを開き、公式クライアントから通常ファイルを送信する。
   承認後にPNG化と復元を経て保存されたファイルを確認する。空ファイル、同名のファイル、
   通常のZIP、大容量ファイルも試す。元ファイルと保存結果のSHA-256、個数、サイズが一致すること。
   設定で転送用PNGの保存を有効にした場合は、そのPNGからも同じデータを復元できること。

## YajuDrop同士

- **LAN**　受信側でYajuDropを開き、送信側で次の試験を実行する。
  受信側でテスト端末からの転送を承認する。受信ポートは53317を使用する。

```sh
adb shell am instrument -w -e class jp.linkserver.yajudrop.InteropTest#sendBundleToYajuDrop -e yajuIP <受信側のIPv4> -e yajuAlias <受信側の端末名> jp.linkserver.yajudrop.test/androidx.test.runner.AndroidJUnitRunner
```

受信側で `YajuDrop-LAN-動作確認.txt` の内容が改行なしの `LAN round-trip` であること、
`YajuDrop-LAN-test.bin` が0から255までのバイトを繰り返した32 MiBのファイルであることを確認する。
受信側の検証用ファイルは試験後に確認してから削除する。

- **Nearby**　Google Play開発者サービスを使える2台で、受信側は送信方式をLocalSendにしたままにする。
  送信側でファイル、Nearby、相手を選び、双方の番号を照合してから承認する。両方向で試し、
  拒否や中断時にファイルが公開されないこと、再度探索・送信できることを確認する。
- **NFC**　HCE対応端末でYajuDropを開く。別のNFC対応端末で送信ファイルとLocalSendを選び、
  両端末をかざす。受信側と一致する端末IDが表示され、承認後は離しても転送が完了すること。
  別アプリへの移動後やロック中は応答しないこと。

## リリース前に確認する操作

| 条件 | 確認事項 |
|---|---|
| 受信拒否、キャンセル、Wi-Fi切断、PIN誤り | 完了を表示せず、再接続できる。未完成ファイルが公開されない |
| 転送中の回転、別アプリへの移動、スリープ、通知からの復帰 | 同じ転送の進捗が表示され、二重保存されない |
| 処理中のプロセス終了と再起動 | 中断が表示され、作業用ファイルと未公開データが回収される |
| 権限拒否、再度の拒否、端末設定での許可 | 適切な操作が案内され、通信権限がなくても単独変換できる |
| 受信待機中の端末名変更、タブ移動、方式変更 | 新しい名前で両方式を利用でき、画面移動や送信方式の変更で待機が止まらない |
| 縦横の異なる画像、PDF、動画、音声、APK、未知の形式 | 表紙と元ファイルが切れず、プレビューできない形式はアイコンになる |
| ライト、ダーク、Dynamic Color、狭い画面、文字拡大、TalkBack | 選択中の表紙・操作名・進捗が判別でき、ボタンへ到達できる |
| 動きの軽減、システムのアニメーション無効 | 大きな移動を抑え、進捗と完了が正しく表示される |
