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
中断、Quick Shareの端末情報・照合番号・制御フレーム・
ファイルの取り違え・進捗集計・広告更新の抑制を検証する。Wi-Fi Directでグループ作成を依頼した場合の
承認順序と、PNG受信時の最初のデータに限った変換猶予も検査する。
環境変数 `YAJUDROP_TEST_STALL=1` を設定し、`:app:testDebugUnitTest --rerun` を実行すると、
LocalSendの送信を95秒停止してから再開する試験も行う。HTMLレポートは
`app/build/reports/tests/testDebugUnitTest/index.html` と `app/build/reports/lint-results-debug.html` に出力される。

端末をプライベートIPv4のWi-Fiに接続し、Bluetoothと必要に応じて位置情報をオンにする。
YajuDropを開いて必要な権限と通知を許可し、端末名の下の表示から両方式での受信待機を確認する。
端末をロック解除したまま次を実行する。

```sh
adb shell am instrument -w -r -e class jp.linkserver.yajudrop.DeviceTest,jp.linkserver.yajudrop.ScreenTest,jp.linkserver.yajudrop.MotionScreenTest,jp.linkserver.yajudrop.ForegroundReceiverTest jp.linkserver.yajudrop.test/androidx.test.runner.AndroidJUnitRunner
```

`DeviceTest` は全表紙の画素・保存結果、失敗時の取り消し、Keystore、APKのアイコン、
PDFの表紙、動画のサムネイル、音声のアルバムアートなどを検査する。
終了件数に加えてステータスコード `-3` や `-4` の有無を確認する。
Compose試験では変換中のActivity再生成、抽出、画面間の移動と戻る操作に加え、
ボタンの変形と動きの軽減、全表紙の表示寸法、モザイク中の2つの画像と送受信時の移動量を検証する。
`ForegroundReceiverTest` はタブ・設定画面での待機継続、通信方式の連続切り替え、端末名の反映、
両方式の同時待機、Activity再生成後の探索、Quick Shareの探索とバックグラウンドでの解放を検査する。
同じ端末のLANアドレスへHTTPSでPNGを送り、
承認前に別アプリへ移動すると要求が破棄され、復帰すると次の要求を受けられることを確認する。
履歴での拒否、Quick Shareの探索中のLAN着信、承認後のバックグラウンド受信、復元と選択済みファイルの維持も試験する。
追加で `StorageRecoveryTest` では履歴の初回読み込みと追記・消去の順序を、
`UpdateScreenTest` ではインストーラーを開いた後の通知文とキャンセル操作の有無を確認する。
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

## Android標準Quick Shareとの往復

`QuickShareInteropTest#sendToQuickShare` と `#receiveFromQuickShare` には
`-e quickBackend INDEPENDENT`（独立版）、`GOOGLE`（Google Play開発者サービス版）、
`AUTO`（自動）を指定できる。手動指定では起動した方式も検査する。省略時は端末の設定を使う。
Wi-Fi Directの試験ではWi-Fiを有効にしたまま片方だけアクセスポイントから切断し、
両端末のPINを照合する。Bluetoothだけで完了した場合と区別するため、転送中の回線変更と
Wi-Fi Directインターフェースを確認する。

`QuickShareInteropTest#automaticBackendAndSwitch` は、Google Play開発者サービスの有無にかかわらず
`-e expectBackend INDEPENDENT` を指定する。手動で両方式を選んだ後、自動で独立版に戻ることを検査する。
`transfer.quickshare.independent.IndependentConnectionTest` は同一端末のTCPループバックで
暗号化・取り消し・拒否・再接続を検査する。これらと純正端末への実転送は別々に記録する。

`DirectGroupTest#hostBands` に `-e hostBands true` を渡すと、単体でWi-Fi Directのグループ作成を試す。
他のWi-Fi Direct接続がない状態で、AP接続中と未接続の両方で実行する。出力の `requested=0` は
5 GHz自動、`requested=null` は2.4 GHz自動、数値は指定したMHzを示す。成功した周波数は `actual` で確認する。
実転送時は両端の `ip -4 -o addr show` と `dumpsys wifip2p` でグループの所有者と周波数を記録し、
`dumpsys wifi` のAP周波数と区別する。単体のグループ作成だけでは相互運用の確認にならない。

GMSのない端末で独立版の起動だけを検査するには `#independentWithoutPlayServices` に
`-e noGms true` を渡す。パッケージの有無は端末側の `pm list packages` でも確認する。
`transfer.quickshare.independent.BulkBenchmark` に `-e bench true` を渡すと、128 MiBの試験データで
読み書き、ハッシュ計算、暗号化したTCPループバックを計測する。`YajuBench` の各チャンクサイズの
初回は除外し、残る3回の中央値を比較する。送受信は並行するため各処理時間は加算しない。
ARTの割り当て統計はOSによって減少する場合がある。実際の割り当て量とみなさない。

両方式の比較には同じ送受信端末・ネットワーク・ファイルを使う。以下は
`QuickShareInteropTest` の実機試験用の追加引数。いずれもPINは双方の画面で照合する。

- `rediscoverStockPeer` に `-e scanRounds 5 -e holdMs 45000` を指定すると、5回探索し、
  最後は45秒間、同じ端末が3秒以上連続して消えないことを確認する。相手の受信画面は開いたままにする。
- 送受信ともに `-e ordinary true -e sizes 33554432,16842752,16711680 -e reportPhases true`
  で計64 MiBの通常ファイル3件、`-e ordinary true -e sizes 1073741824` で1 GiBの
  通常ファイル1件を指定できる。受信側の照合には各ファイルの先頭から0〜255を繰り返す試験データを使う。
  送信元の `fixture` 表示を控え、純正側で受信した全件のサイズとSHA-256を検証する。
- 送信に `-e expect cancel -e cancelAt 15 -e reconnect true` を追加すると、転送中に
  アプリで取り消し、同じ選択内容のまま再探索・再送する。通信断は `-e expect disconnect -e reconnect true`
  を指定し、LAN転送の途中で相手のWi-Fiを一度切ってから元に戻す。受信画面を開き直し、再度PINを確認する。
  途中のファイルが相手側に残る場合があるので、再送後は実際に完了したファイルを照合する。
- 速度は同じ区間で比較する。`phase TRANSFER` から `phase DONE` までには切断処理や
  受信後の検証・保存も含まれる。`first to last byte sample` は進捗通知に基づく近似値。

### 別々のネットワークからの試験

1. Android実機2台のBluetoothとWi-Fiをオンにする。片方だけをアクセスポイントに接続し、
   もう片方はWi-Fiをオンのまま未接続にする。開始前後に両端末で `adb shell ip -o -4 addr show`
   を確認する。同じLANでの試験は別に扱う。
2. 受信側では[標準Quick Share](https://support.google.com/android/answer/15728591?hl=ja)の
   受信画面を開く。相手の表示名を確認し、送信側だけにYajuDropとテストAPKを入れる。
   以下の `<peer>` は相手の正確な表示名。空白や日本語を含む場合は
   `-e quickPeer64 <UTF-8のURL-safe Base64>` でも指定できる。
3. 次の試験は送信用のデータを端末内で生成し、MURの表紙に格納して相手を検索する。
   両画面に同じ4桁が出た場合だけ、相手と内容を確認して両方の画面で承認する。
   試験から相手の承認操作は行わない。

```sh
adb shell am instrument -w -r -e class jp.linkserver.yajudrop.QuickShareInteropTest#sendToQuickShare -e quickPeer <peer> -e blocks 1024 jp.linkserver.yajudrop.test/androidx.test.runner.AndroidJUnitRunner
```

4. 標準側に届くのは `YajuDrop-xxxxxxxx.png` 1件。画像編集や再保存をせず、次の試験が
   `quick=ready` になったらファイルとして標準Quick Shareから `YajuDrop-QA` 宛に送り返す。
   PINを照合する。試験はネットワーク上のバイト数と進捗の整合、表紙の切り替え、
   復元したサイズとSHA-256を検査する。端末内の試験ファイルは自動で回収する。
   標準側の受信ファイルだけは対象を確認して試験後に削除する。
   標準側で送信先が見えても「選択されていません」と表示される場合は、
   ファイルアプリで対象のPNGを選び、共有メニューからQuick Shareを開き直す。
   テスト用アプリから共有する場合も `ACTION_SEND` に読み取り可能な `content://` のURIを
   `EXTRA_STREAM` と `ClipData` で渡し、読み取り権限を一時付与する。

```sh
adb shell am instrument -w -r -e class jp.linkserver.yajudrop.QuickShareInteropTest#receiveFromQuickShare -e quickPeer <peer> -e blocks 1024 -e ordinary false -e preset AKIRA -e expectedCover MUR jp.linkserver.yajudrop.test/androidx.test.runner.AndroidJUnitRunner
```

5. 通常のバイナリでも手順4を繰り返す。1ブロックは0～255のバイト列を256回繰り返した
   65,536バイト。例として `python -c "open('sample.bin','wb').write(bytes(range(256))*8192)"`
   で生成した2 MiBのファイルを `-e blocks 32 -e ordinary true` で受信する。
   通常ファイルでは `-e expectedCover` を指定せず、PNGを生成せずに保存されることを確認する。
   何件かまとめて送る場合は各ファイルのブロック数を `-e blocks 32,64,96` のように指定する。
   ブロック境界以外は `-e sizes 17,257,65537` のようにバイト数を指定する。`sizes` は
   `blocks` より優先される。各ファイルで0から始まる同じバイト列を指定した長さで切る。
   `-e expectedCover MUR` は受信後の実PNGと、アニメーション有効時の着地までの表紙を検査する。
   小さなファイルでは完了時に初めて先頭を読める場合がある。転送途中の表示も確認するときは、
   大きなファイルで `-e earlyCover true` を指定する。全バイト到着後だけの表示は早期表示に数えない。
   空ファイルは `-e blocks 0` で試せる。標準側から送るときは送信前の選択件数を確認する。
   標準アプリが0バイトの入力を選択対象から外した場合、受信試験の成功には数えない。
6. 送受信の役割を入れ替える。少量のデータと数十MiB以上のデータの両方を試す。
   大きい場合は `-e transferTimeoutMs 1800000` でテスト側の制限時間を延ばせる。
   転送中の両端末のインターフェース、開発者サービスが記録する接続媒体の遷移、
   FILEの媒体、切断後の一時ネットワーク解放と以前の接続の復帰を照合する。
   Wi-Fiホットスポット、Wi-Fi Direct、Bluetoothだけの転送は区別する。
   もともとWi-Fiに接続していた側では `-e checkLanRecovery true` を付けられる。
   試験後に元のIPv4アドレスと両方式の待機に戻るまで待ち、同じ端末のLocalSendの登録APIに
   元の指紋を指定してHTTPSで接続する。公式LocalSendとの相互運用は別途試験する。
   通信速度や単独のインターフェース名だけで経路を断定しない。
   Wi-Fiを一時的にオフにできる端末では、512 KiB程度のファイルでも両方向を試す。
   受信開始時の0%表示と待機表示、最初のバイト数、通信経路の変更中に進捗が先行しないことを確認する。
   端末の設定がオフでも一時アクセスポイントが使われる場合がある。終了後は元の接続に戻す。
7. `-e expect reject` は受信側で拒否、`-e expect timeout` は承認せずに待つ。
   `-e expect cancel` はYajuDropで転送中にキャンセル、`-e expect disconnect` は
   相手側で切断する。受信ファイルが公開されず、再接続できることを確認する。
   転送中の画面移動、ロックと復帰、通知からの復帰時にも進捗と保存結果を検査する。
   Quick Shareの送信試験では、拒否や切断後に前面で「送信先を選び直す」を押し、
   同じファイルを選んだまま探索に戻ること、以前の相手に再送されないことも検査する。
   `-e recreatePrompt true` で番号の確認中にActivityを再生成し、同じ確認要求が残ることを検査できる。
   転送中も試す場合は数十MiB以上のデータで `-e recreateAt 15` を追加する。
   15%以上になったところで再生成し、転送の向きと接続、バイト数の連続性を検査する。

受信試験で `-e expect cancel -e cancelDuring SAVE` を指定すると、通信後に保存済みのバイト数が
0と全体の間にある時点で自動的にキャンセルする。受信先の公開済み・保存中の行が試験前と一致し、
作業ディレクトリが空になることを検査する。`READ`（受信後の読み込み）、`VERIFY`（PNGの検証）、
`EXPAND`（複数ファイルの展開）、`DECODE`（復元）も指定できる。
処理途中を観測できるよう、数十～数百MiBの試験ファイルを使う。

通知のテストは通知を許可して十分大きなファイルを選び、片方の試験に
`-e notificationAt 6` を付ける。転送が6%に達するとアプリが背面に移る。
`notification open` が出たら30秒以内に進行中の通知をタップする。
同じ接続で転送を続けられることと、通知に表示された進捗が実際の転送量を超えていないことを確認する。
中止も試す場合は `-e expect cancel` を併用し、`notification cancel` が出たら
通知の「キャンセル」を押す。いずれの場合も転送終了後に以前の操作が無効になることを検査する。
`-e invokeNotification true` では、Androidに登録した通知から実際の `PendingIntent` を取り出して
呼び出す。通知欄の見え方やタップ操作は機種ごとに、オプションを付けずに別途確認する。
送信側の `-e checkPairNotice true` は、番号の確認が必要になった時点で通知の案内を確認し、
通知から進捗画面に戻り、同じPINが表示されることを確認する。送信側で追加の操作は行わない。

探索だけを繰り返す場合は、送信試験のメソッド名を `rediscoverStockPeer` に変更して
`-e scanRounds 6` を付ける。相手は受信画面を開いたままにする。試験は接続要求を送らず、
Quick ShareとLocalSendを往復し、各回の再発見、前回の候補の消去、Quick Share待機の継続を確認する。

### 独立版と別の共有アプリが同じ端末で待機する場合

受信端末をWi-Fiアクセスポイントから切断し、Bluetoothはオンにする。FEF3を使う別の共有アプリと
YajuDropの独立版を別々の端末名で待機させる。送信端末の標準Quick ShareからYajuDropの端末名を選ぶ。
YajuDropに受信確認が届き、照合番号が一致することを確認してテスト用の短いメッセージを受信する。
両端の完了表示と受信した本文を確認する。広告の検出だけで接続成功と判定しない。

### Nearbyの5 GHz Wi-Fi Direct切り替え

Android 14以降の2台で、片方だけを5180～5240 MHzのAPに接続し、もう片方はWi-Fiをオンにして
APから切断する。`-e transport NEARBY -e blocks 256 -e expectDirect true -e reportPhases true` で
送受信を入れ替えて試す。APと同じ周波数が両端末の参加候補にある場合は、片方が作成できなくても
もう片方が作成し、両端の `group formed frequency` が一致することを確認する。両端の
`high bandwidth true` と受信側の `digest verified` まで確認する。

### 標準Quick Shareから独立版へのWi-Fi Direct切り替え

受信端末はWi-FiをオンにしてAPから切断し、送信端末は5 GHzのAPに接続する。
短いメッセージと8 MiBのテストファイルを別々に送る。受信側の5 GHzグループ作成候補が
5260～5720 MHzだけの場合も、送信側のAPの周波数が5180～5240 MHzで受信側の参加候補にあれば、
その周波数での作成を試すことを確認する。送信側の参加候補にAPの周波数がない場合は、
`independent probe unlisted peer station` と実際の転送周波数を照合する。
接続情報の送信前に作成できなかった場合は、相手への作成依頼または2.4 GHzでの作成を確認する。
受信側の `independent upgraded medium=8` と送信側の `WIFI_DIRECT` での転送を照合する。
受信側が `Direct listening ipv6=true` の場合は、`Direct accepted ipv6` で実際の接続を確認し、
送信側のグループ参加後に `ESTABLISH_CONNECTION_FAILED` が発生していないか調べる。
自動選択の検査は `-e quickBackend AUTO` を使い、手動の独立版指定と区別する。
グループ形成やIP取得のログだけでは切り替え完了と判定しない。
送受信したファイルのサイズとSHA-256が一致し、終了後にグループが解放されることを確認する。

### 同名のファイルを標準Quick Shareから受け取る

別々のフォルダに同じ日本語名でサイズの違う試験ファイルを作り、標準Quick Shareで一緒に送る。
同じファイルを繰り返し指定すると、送信側で1件にまとめられる場合がある。
受信試験に `-e ordinary true -e duplicateNames true` と各ファイルのサイズを指定する。
受信依頼に同名の項目が届き、保存後に別々の名前とURIで開けること、表示名がMediaStoreと一致し、
サイズとSHA-256が元のファイルに対応することを確認する。

### 複数ファイルを1枚のPNGで往復する

1. 送信試験の `-e blocks` に `128,0,64` を指定する。8 MiB、0バイト、4 MiBの3件に
   それぞれ異なる日本語の名前が付く。標準の受信画面でPNGが1件だけ届くことを確認する。
2. 標準側でそのPNGのバイト数とファイル名を確認してから、受信試験に
   `-e blocks 128,0,64 -e namedBundle true -e ordinary false -e wireSize <バイト数> -e expectedFirst <PNG名>`
   を指定して送り返す。3件の順番、名前、空ファイルを含むサイズ、SHA-256を照合する。
   `wireSize` は格納前の合計サイズとは異なる。
3. 破損検出の試験には別のコピーを使う。画像データを保ったままデータレコードの1バイトだけを変え、
   CRCを変更せずに標準側から送る。受信試験で `-e expect damaged` と変更後のPNG名を指定し、
   エラーになり、通常ファイル扱いでの再格納や部分的な保存が起きないことを確認する。

大容量の送信試験では `-e prepareInBackground true` で試験データの生成中だけ
YajuDropを背面に移せる。`quick=inputs ready` が出たら、60秒以内にYajuDropを前面に戻し、
相手側でQuick Shareの受信画面を開く。`-e transferTimeoutMs` はPNG作成と転送それぞれの待ち時間に
適用する。接続・番号照合の待ち時間にはPNG作成時間を含めない。

### 標準側に届いた試験PNGを独立に照合する

送信試験で生成したPNGは、[検査ツール](../tools/check_quick_share.py)でも確認できる。
Python 3.9以降の標準ライブラリだけを使う。元のサイズをバイト単位で順に渡す。
既定の表紙はMUR。別の表紙を選んだ場合は `--preset` にプリセットIDを指定する。

```sh
python tools/check_quick_share.py received.png 8388608 0 4194304
```

大容量の場合はバイナリをそのまま渡せるシェル（Bash、PowerShell 7.4以降など）で、
受信した端末のファイルから直接読み込める。次の例は `-e sizes 4294967313,0,17` で
ZIP64を含む3件を送った場合。端末とパスは実際の受信先に合わせる。

```sh
adb -s <受信側> exec-out cat "/sdcard/Download/Quick Share/YajuDrop-xxxxxxxx.png" | python tools/check_quick_share.py - 4294967313 0 17
```

PNGの全チャンクのCRC、OpenINMUのヘッダーと連番、全体および各ファイルのSHA-256、
各ファイルのCRCと試験用バイト列を検査する。複数ファイルではZIP64を含む中央ディレクトリの
名前・サイズ・位置も照合する。ファイルを展開して保存する処理はない。
標準側のPNGの内容と、送り返したときのAndroidでの復元結果はそれぞれ確認する。

標準側の端末にテストAPKも入っていれば、受信したファイルを「変換」から直接検査できる。
次の例のファイル名と `wireSize` は実際に届いたPNGの名前とバイト数に置き換える。
`sizes` と `namedBundle` は送信時の指定に合わせる。

```sh
adb -s <受信側> shell am instrument -w -r -e class jp.linkserver.yajudrop.QuickShareInteropTest#restoreStockDownload -e stockPng YajuDrop-xxxxxxxx.png -e wireSize <PNGのバイト数> -e sizes 4294967313,0,17 -e namedBundle true jp.linkserver.yajudrop.test/androidx.test.runner.AndroidJUnitRunner
```

書類選択画面が開いたら90秒以内に対象の試験PNGを選ぶ。ファイル名、容量、表紙、復元後の
ファイル名とSHA-256を検査する。復元した試験結果だけを削除し、受け取ったPNGは残す。
逆方向の送信は別途試験する。

### BLEの実機確認

他の送受信端末がない場所で、両端末の機能を有効にし、観測側から先に実行する。
送信画面の合図と受信サービスの広告は別に検査する。次の試験では相手を選ばず、ファイルも送らない。

```sh
adb -s <観測側> shell am instrument -w -r -e class jp.linkserver.yajudrop.QuickShareBeaconTest#fastInitiation -e beacon silent jp.linkserver.yajudrop.test/androidx.test.runner.AndroidJUnitRunner
adb -s <送信側> shell am instrument -w -r -e class jp.linkserver.yajudrop.QuickShareInteropTest#signalFromSendScreen -e sendBeacon true jp.linkserver.yajudrop.test/androidx.test.runner.AndroidJUnitRunner
```

- `quick=listening` から15秒以内に、別のターミナルで送信側のコマンドを実行する。
  通知を求めない合図が届くこと、LocalSendに戻ると探索が止まることを確認する。
  停止後は観測側のみ `-e beacon absent` で再確認する。標準の送信画面からの合図を
  調べる場合は `-e beacon present` にして、もう一方で標準の送信画面を開く。
- 受信広告を確認するには、観測側のメソッド名を `connectionsAdvertisement` に変更し、
  `-e beacon silent` を `-e connectionsBeacon sharing` に置き換える。
  標準の受信画面またはYajuDropを別端末で開く。
  [通常の広告ヘッダー](https://github.com/google/nearby/blob/6b32ce8a7484d7f1f9fb9625576287e04f4b7179/connections/implementation/mediums/ble/ble_advertisement_header.cc)
  と[拡張広告](https://github.com/google/nearby/blob/6b32ce8a7484d7f1f9fb9625576287e04f4b7179/connections/implementation/mediums/ble/ble_advertisement.cc)
  の両方を調べる。Bluetoothアドレスや広告本文は記録しない。
  標準サービスの広告やBloomフィルターの偽陽性もあるので、相手の確認と往復転送は別途実施する。

### Quick Share用プロセスの終了と復帰

試験専用の端末で実行する。次のテストは自アプリと同じUIDを持つ
`:quickshare` プロセスを確認し、それだけを終了する。標準Quick ShareやGoogle Play開発者サービスは終了しない。

```sh
adb shell am instrument -w -r -e class jp.linkserver.yajudrop.QuickShareInteropTest#recoverIdleRadio -e restartQuick true jp.linkserver.yajudrop.test/androidx.test.runner.AndroidJUnitRunner
```

- 探索と受信待機が復帰し、LocalSendの待受が置き換わっていないことを検査する。
  `-e repeatFailure true` を追加すると、再度停止した際に自動起動を繰り返さず、
  再検索ボタンで復帰できることを確認する。
- 実機2台の転送中は `-e quickBackend GOOGLE -e expect disconnect -e dropRadioAt 10` を送信側か受信側の試験に加える。
  10%以上転送した時点で停止させ、転送失敗、未完了の結果を公開しないこと、
  確認画面の破棄と待機の復帰を確認する。通常の試験ではプロセスを終了しない。

### 受信したメッセージの保持

メッセージの受信後、コピーする前に次の受信要求を送る。先の本文が表示されたままコピーでき、
コピー後または結果画面を閉じた後に次の受信確認が表示されることを確かめる。
次の要求が先に取り消された場合は、確認画面が表示されないことも確認する。

### 自動選択と試験用の方式指定

通常の送信は自動選択を使う。`ForegroundReceiverTest` の
`automaticDiscoveryAndActorOrderSurviveRecreation` でActivity再生成後の同時探索と表示順、
`routeOverrideSurvivesRecreationAndBothListenersResume` で試験用の方式指定と受信待機の再開を確認する。
方式指定は同一プロセス内だけで維持する。設定の「Quick Shareの通信方式」はQuick Shareの実装を選ぶ項目。

2台の `QuickShareInteropTest` では `-e automatic true` を指定すると、通常の自動選択を使う。
`-e transport` は実際に選ばれるべき方式を指定する。省略時は `QUICK_SHARE`。

- 共通LANありでは両側に `-e transport LAN -e race true`、送信側に `-e expectBoth true -e expectYaju true`。
  両方式で同一相手の検出を待ち、一覧の1件への統合、YajuDrop表示、IPとポートを確認する。
  端末IDを照合して送信する。Nearbyが選ばれた場合は両端末で番号も照合する。
  `quick=chosen` のLANは24 KiBに対する応答時間（ns）。未測定はnull。
  Debugの `YajuLink` で `sample` のサイズと接続・書き込み・受信時間、`prediction` の予測、
  `route selected` の理由、`observed direct` の接続時間と本転送時間を確認できる。
  追加測定は対応端末だけで最大1回。実績の反映は送信側プロセスを維持して比較する。
  LAN広告だけ届く隔離環境では、LAN表示直後と5秒後の両方でタップし、タップ後に届いた
  OpenYJTNP広告も使えること、受信要求が1回であること、復元後のSHA-256を確認する。
  受信承認前に送信側を終了した場合は、受信要求が消えて次の送信を受けられることも確認する。
  `-e reportPhases true` でREADYからCONNECTまたはAPPROVALまでの時間を確認できる。
- 接続失敗を試す場合、受信側だけ `-e dropBeforeOffer LAN` または `-e dropBeforeOffer NEARBY` を追加する。
  送信側の端末ID確認画面で受信側に対し `adb shell run-as jp.linkserver.yajudrop touch cache/drop-before-offer`
  を実行する。`quick=disabled` の表示後に送信を承認し、残った経路で復元まで完了することを確認する。
- 共通LANなしでは次の専用経路試験に `-e automatic true` を追加する。
- 純正LocalSendと純正Quick Shareでは各方式の表示を確認する。同名の別端末が消えていないことも確認する。

切り替え時間の調査では、端末ごとに同一時計で接続要求、ホットスポット起動、接続情報の通知、
スキャンでの発見、回線変更通知、ファイル転送を区別する。Bluetoothでデータを流した時間は
Wi-Fi経路を準備した時間と重なるため、加算しない。

### 純正の受信画面を開いた状態での専用経路

両端末で `QuickShareInteropTest` の送受信を実行し、両方に `-e transport NEARBY -e expectDirect true`、
送信側に `-e expectYaju true` を指定する。共通LAN・USBテザリング・VPNのない状態で開始する。
テストの起動で分割画面が解除される端末は `-e waitForSplit true` を追加し、
`quick=open split` で純正の受信画面とテスト中のYajuDropを分割表示する。
受信側の準備完了後に送信側を起動し、端末名と確認番号が一致した場合だけ承認する。
承認直前と転送中の両画面の表示、`direct sender true` と `direct receiver true`、
実バイト数、復元後のダイジェストを確認する。送受信を入れ替えて繰り返す。
専用サービスの利用と、実際の無線媒体の確認は分けて行う。

### 従来の方式との共存

`ForegroundReceiverTest#pendingLocalSendProtectsTheLinkUntilTheDecision` は、端末内で
LocalSendの受信確認中にActivityを再生成し、Quick Shareの一時停止、LocalSendの
待機の維持、送信側の取り消し・受信拒否・受信完了後の再開を検査する。
取り消された依頼を後から承認しても転送が始まらないことも確認する。

Android 10～12Lの試験端末ではWi-Fiに接続し、位置情報を「次回から表示しない」で拒否してから
`QuickShareInteropTest#deniedLocationKeepsLocalSend` を `-e deniedLocation true` で実行する。
Quick Shareの権限案内、設定への導線、LocalSendの待機を検査する。
試験後は端末の設定から位置情報の許可を元に戻す。

Wi-Fiに接続した試験端末でBluetoothをオフにして、`-e bluetoothOff true` を付けて
`QuickShareInteropTest#disabledBluetoothKeepsLocalSend` を実行し、LocalSendの待機とBluetoothの案内を確認する。
`-e restoreBluetooth true` も指定すると、Androidの確認画面が開く。Bluetoothをオンにすると
両方式が受信待機に戻る。試験終了後は端末を元の設定に戻す。

Wi-Fi以外のLANやVPNを使用していない試験端末で `-e switchWifi true` を付けて
`QuickShareInteropTest#wifiHandoverRetainsRadioListeners` を実行する。アプリを前面に保ち、
`disconnect Wi-Fi` でWi-Fiをオフにし、`restore Wi-Fi` で元に戻す。LocalSendの待機と端末一覧が
接続に従って更新され、Quick Shareの探索と待機が維持されることを検査する。
携帯回線だけの端末では `-e cellularOnly true` と `QuickShareInteropTest#mobileDataDoesNotStartLanDiscovery`
を使う。携帯回線にプライベートIPv4が割り当てられていてもLocalSendを開始せず、
Quick Shareを利用できることを検査する。

### OpenYJTNPの通常画面試験

共通LANを使わず、受信側を前面に置く。送信側で16 MiBの試験ファイルを選び、送信先の
「YajuDrop Nearby」を確認する。表示直後、5秒後、10秒後、30秒後の各条件で
両方向8回ずつ試す。画面操作に要した実際の待ち時間も記録する。PINが一致する場合だけ
受信側で承認し、保存した元ファイルのSHA-256を送信前と比較する。

送信側のDebugログ `YajuLink` は `control paired ble` → `confirmation sender` → 受信側の承認
→ `approved encoding start` → `encoding ready` → `first data sending=true` の順に各1回出ること。
受信側の承認待ち、受信拒否、接続失敗では格納が始まらないことを確認する。
グループ作成側と参加側で `group start` と `group formed` を対応付ける。作成要求の拒否、
参加中の `client formation failed`、未形成の待ち時間超過、IP取得後のTLS失敗を区別する。
`scanAll=true` のときは参加側の `group formed` で実際の周波数を確認する。
作成側の通知が5 GHzでも参加時点で2.4 GHzに切り替わることがあるため、
`fallback=true` の再作成回数と実際に2.4 GHzで参加した回数は別々に数える。

`private peer tapped` から `PIN drawn sending=true`、
受信承認から `first data sending=false` を測定する。到達回数、中央値、P95、最大値、
5秒以内の件数を各方向で集計し、未到達やタイムアウトも分母に残す。認証前のソケット再試行、
5 GHzからの切り替え、受信拒否、接続中断を区別し、ファイル紹介や保存の重複がないか確認する。
同名の純正Quick Shareが見えても独立した行であること、同じセッションのLocalSendは自動選択時に
「YajuDrop LocalSend」とIPアドレスを表示することも確認する。純正互換の試験は別途行う。

### YajuDrop同士の双方向転送

両端末にテストAPKを入れ、受信試験を先に開始する。両方に同じ `-e transport NEARBY`
または `-e transport LAN` を付け、送信側に `-e localAlias YD-QA-A -e quickPeer YD-QA-B`、
受信側に `-e localAlias YD-QA-B -e quickPeer YD-QA-A` を指定する。LAN試験は同一Wi-Fiに接続し
端末IDを、Nearbyでは双方の番号を照合する。LocalSendの受信確認中はQuick Shareが止まり、
処理後に前面で両方式が待機に戻ることも検査する。YajuDrop同士の結果は標準Quick Shareとの
相互運用試験とは分けて記録する。

受信側の広告が見えていても、BLEでの接続が確立するとは限らない。探索成功、番号照合、
ファイル受信、復元を別々に確認し、番号表示前の失敗を受信拒否として扱わない。

直接転送の速度比較では、Android 10または11側だけをWi-Fiに接続し、Android 12以降の端末は
Wi-Fiをオンのまま未接続にする。両方に `-e blocks 1024 -e reportPhases true`、
受信側に `-e ordinary false -e expectedCover MUR` を追加し、役割を交互に入れ替える。
各回で事前の接続状態への復帰を待ち、転送時のインターフェース、媒体、回線切り替え時間、
送信側の `CONNECT` から `TRANSFER`、`TRANSFER` から `DONE` を分けて記録する。
承認時間を含む全体時間も比較する。受信側のSHA-256、失敗・キャンセル時のロック解放、
8 MiB未満および標準端末での通常接続も確認する。

### 大容量の直接受信

通常ファイルを使う場合は、0から255までを繰り返した64 KiBを1ブロックとし、
2 GiBなら `-e blocks 32768`、32ビット境界の直前なら `-e blocks 32767` にする。
符号なし32ビットの上限を越える場合は `-e sizes 4294967313` で4 GiBと17バイトを試す。
末尾の17バイトは0から16までの値を順に並べる。通常ファイル1件の受信時には、
作業用コピーと保存先を考慮して受信端末にファイルサイズの3倍以上の空きを用意する。
試験で指定できる合計サイズは8 GiBまで。1 GiB以上では `-e reportPhases true` により
通信中の実バイト数が約10%ごとに出力される。画面を閉じていても進捗を確認できる。
別の共有に誤って応答しないよう、先頭ファイル名を `-e expectedFirst YajuDrop-QC32768.bin` で照合できる。
長時間試験では `-e transferTimeoutMs 3600000 -e ordinary true -e reportPhases true` を追加する。
確認番号の一致を確認してから受信する。転送中にホームへ戻り、通知から復帰する。
完了後には送受信バイト数、元データとのSHA-256の一致、一時ファイルの解放を確認する。
端末内のコピーに十分な時間がかかる試験では `-e checkCopy true` で、
受信完了後の確認処理が通信と別に進むことも検査する。

## 公式LocalSendとの往復

1. [公式クライアント](https://github.com/localsend/localsend/releases) を別の端末で起動する。
   HTTPS、ポート53317、端末名 `YajuDrop-QA` に設定する。自動受信は無効にする。
   CLIなら空のテスト用ディレクトリで `localsend-cli --alias YajuDrop-QA --destination .` を実行する。
2. 以下の `<ip>` を相手のIPv4アドレスに置き換えて実行する。
   相手が標準ポート以外を使う場合は `-e receiverPort <相手のポート>` を追加する。
   マルチキャスト経由の探索を試すには `-e discovery true` を追加する。
   返信前に送信方式をQuick Shareに変更して両方式の待機を確認するには `-e dual true` を追加する。
   テスト中だけ送信端末の表示名を変える場合は `-e localAlias YD-QA-Sender` を指定する。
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
   承認後に直接保存されたファイルを確認する。空ファイル、同名のファイル、
   通常のZIP、大容量ファイルも試す。元ファイルと保存結果のSHA-256、個数、サイズが一致すること。
   通常ファイルは `Download/YajuDrop/` にだけ保存されること。
6. 「受信した男優も保存」が初期状態でオフであることを確認する。通常の写真、動画、格納済みPNGを
   まとめて受信し、写真・動画と復元した元ファイルだけが保存されることを確認する。
7. 設定をオンにして再受信し、`Download/YajuDrop/Encoded/` に受信した格納済みPNGだけが追加され、
   送信元のPNGとSHA-256が一致することを確認する。オンのまま送信しても端末内にPNGが増えないこと。
   ファイルマネージャー、ギャラリーのアルバム表示、バックグラウンド受信後の通知、
   履歴の「開く」と共有を確認する。アルバム表示はギャラリーの絞り込み設定にも依存する。

## YajuDrop同士

- **LAN**　受信側でYajuDropを開き、送信側で次の試験を実行する。
  受信側でテスト端末からの転送を承認する。受信ポートは53317を使用する。

```sh
adb shell am instrument -w -e class jp.linkserver.yajudrop.InteropTest#sendBundleToYajuDrop -e yajuIP <受信側のIPv4> -e yajuAlias <受信側の端末名> jp.linkserver.yajudrop.test/androidx.test.runner.AndroidJUnitRunner
```

受信側で `YajuDrop-LAN-動作確認.txt` の内容が改行なしの `LAN round-trip` であること、
`YajuDrop-LAN-test.bin` が0から255までのバイトを繰り返した32 MiBのファイルであることを確認する。
受信側の検証用ファイルは試験後に確認してから削除する。

- **Quick Share**　Google Play開発者サービスを使える2台で、受信側は送信方式をLocalSendにしたままにする。
  送信側でファイル、Quick Share、相手を選び、双方の番号を照合してから受信側で承認する。両方向で試し、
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

### Nearbyの長い端末名とロゴ操作

2台のテスト端末で `NearbyPairTest#exchange` をほぼ同時に起動する。
両方に `-e pairKey <試験ごとに異なる小文字16進8桁> -e full yes -e rounds 4` を指定し、
片方だけに `-e first yes` を付ける。Bluetooth関連の権限はあらかじめ許可する。
アプリ内の端末名は変更せず、試験専用の名前で末尾の異なる2台を探索する。
`-e rotate yes` を両方に追加すると送受信前に角度更新と終了位置を双方向で検査する。

`foundMs` は探索から完全名の取得まで、`pinMs` は送信処理開始から照合番号の通知まで、
`sentMs` は送信処理全体のミリ秒。試験用の小さなPNGをBLEで交互に転送し、受信側は
バイト単位で照合する。通常のUI、手動承認、Wi-Fi Directの速度はこの測定に含まれない。

ホーム画面での操作は両端末をロック解除し、アニメーション有効の状態で
`ScreenTest#pairedLogoGesture` を片方は `-e logoSide drive`、もう片方は
`-e logoSide follow` で起動する。操作側が長押しで半周回し、両端末で通常回転からの
位相変化を検査する。周囲に別のYajuDrop端末がない環境を使う。
