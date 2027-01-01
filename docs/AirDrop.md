# AirDrop相互運用の技術検証レポート

調査日　2027年1月1日

**YajuDropのAirDrop実験機能は削除した。** この文書は、Androidで純正AirDropと相互運用するための条件と、試作で確認できた範囲を記録する。

Nothing Phone (4a) と Windows の間では、同じLAN上でAirDropのファイル転送形式を使って双方向に送受信できた。一方、検証時のPhone (4a)では、通常アプリとADB起動のShizukuのどちらでも、Apple Wireless Direct Link（AWDL）を制御するための経路を確認できなかった。iPhone・Macは試験環境になく、**Apple純正AirDropとの探索・認証・転送はすべて未検証**である。

## 1. どこまで確認できたか

| 対象 | 確認できたこと | 未確認のこと |
|---|---|---|
| 近接検出 | AndroidとWindowsで試験用BLE広告を双方向に検出 | 純正AirDropの起動、Apple端末からの発見 |
| 無線リンク | 既存LANのIPv4とリンクローカルIPv6で通信 | AWDL上での時刻同期、チャネル制御、フレームの送受信 |
| 相手の認証 | 試作独自の証明書登録、相互TLS、転送ごとの承認 | Apple署名の本人確認、連絡先限定モード、AppleのAirDropコード |
| 転送・保存 | Windowsの模擬ピアとの申請、拒否、送受信、検証、復旧 | Appleの各OSが受理する形式と動作の差 |
| Google純正Quick Share | 対応機のシステム構成とアプリのアクセス権 | Apple端末との転送時の内部処理、対応機で報告された不調の原因 |

[Appleのセキュリティ資料](https://support.apple.com/guide/security/airdrop-security-sec2261183f4/web)によると、AirDropはBLEで近くの相手に知らせ、AppleのピアツーピアWi-Fi上にTLS接続を確立する。同じLANでサービスを広告しても、この無線リンクは確立されない。「すべての人」に設定した場合も無線リンクが必要で、[OSの組み合わせによっては非連絡先とのコード交換も必要になる](https://support.apple.com/en-euro/119857)。

## 2. Googleの対応機と非対応機の差

USB接続した2台で、Androidのパッケージ情報、サービスの起動定義、ロード済みモジュール、無線デバイスを比較した。Google Play開発者サービス（GMS）は同じビルドだった。

| 実機での観測 | Phone (4a) / A069 | Phone (3) / A024 |
|---|---|---|
| Android / Nothing OS | 17 / C5.0-261209-1814 | 17 / C5.0-261127-1550 |
| GMS | 26.50.31（260400-1043742057） | 同左 |
| Wi-Fi / Linux | WCN6750_V2 / 6.1.172 | WCN7750 / 6.6.127 |
| Wi-Fi Direct・Wi-Fi Aware | 対応 | 対応 |
| Quick Share拡張 `com.google.android.mosey` | 未検出 | 特権システムアプリ、1.0.1019059359 |
| `mosey_server` の起動定義 | 未検出 | `NET_ADMIN`、`NET_RAW` を指定 |
| `/sys/class/ieee80211` | `phy0` | `phy1`、`wonder` |
| `wonder` カーネルモジュール | 未検出 | ロード済み。依存先に `cfg80211` と `mac80211` |
| 拡張の共有サービス | 該当なし | `ExternalSharingService` が有効 |

### 対応機の仕組み

[Nothingの発表](https://nothing.community/d/65383/1)はGoogle・Qualcommとの共同開発を明記している。[Googleの説明](https://blog.google/security/android-quick-share-support-for-airdrop-security/)では相互運用層にRustを使い、端末間を直接接続する。[NetSPIの評価報告書](https://www.netspi.com/wp-content/uploads/2025/11/google-feature-review-report.pdf)には対象パッケージとして `com.google.android.mosey` が記載されている。

Phone (3)の `/system_ext/etc/init/mosey.rc` では、専用のAIDLサービスを `system` ユーザーで起動し、ネットワーク管理と生パケット処理に必要な権限を付与する。さらに、[Googleの公開カーネルソース](https://android.googlesource.com/kernel/common/+/8a7c7d3954c2839bb2f6ebe475648ec14b8a2c9f)には、仮想Wi-Fiデバイスを提供するWonderドライバがある。[ベンダードライバとの接続部分](https://android.googlesource.com/kernel/common/+/refs/heads/android-mainline/drivers/android/wonder/wondertap.c)には無線の時刻情報（TSF）を読む処理とチャネルの切替予定を渡す処理がある。

以上から、対応機ではアプリ、OSサービス、無線ドライバが連携していると考えられる。実機のモジュールと公開ソースの完全一致、各層が担うAWDL処理の内訳、実行時の呼び出し順序までは確認していない。

### 一般アプリが使える範囲

通信権限を要求しない検査アプリで各端末を3回ずつ照会し、同じ結果を得た。

- 両機で `ACTION_SEND` と `ACTION_SEND_MULTIPLE` の共有先にGoogle純正Quick Shareがあった。確認したのは共有画面の呼び出し先までであり、転送は開始していない。
- Phone (3)の拡張サービスには `com.google.android.gms.permission.ACCESS_NEARBY_SHARE_API` が必要だった。保護レベルは[署名権限](https://developer.android.com/guide/topics/manifest/permission-element)で、GMSは保有し、YajuDropと検査アプリは保有していなかった。ADB shellへの付与も確認できなかった。
- Phone (4a)には対応機のサービスとドライバが見当たらず、拡張APKやGMSの更新だけで同じ構成を再現できる根拠は得られなかった。Wi-Fiチップ自体の限界や将来のOS対応は判定できない。

Phone (3)で調査時に `mosey_server` は停止中だった。起動設定の `disabled` と `oneshot` は[要求時に起動するサービス](https://source.android.com/docs/core/architecture/aidl/dynamic-aidl)でも使われる。Moseyの応答停止履歴が1件あったが、2026年12月11日の発生で、拡張の更新（12月12日）とGMSの更新（12月17日）より古い。現在の不調をGMSの不具合と断定する材料はない。

## 3. Phone (4a)でのShizuku実測

利用者の許可を得て、ADB起動のShizuku 14.0.42-nextで `Shizuku.getUid()` と `UserService` の実行UIDを確認した。通常アプリとUserServiceでは同一のネイティブ処理を各3回、ADB shellでは同じCソースのコマンド版を1回実行した。SELinuxはEnforcingだった。

| 検査 | 通常アプリ | ADB shell | Shizuku UserService |
|---|---|---|---|
| 実行UID | アプリ固有 | 2000 | 2000 |
| Linuxの実効・許可ケーパビリティ | ともに0 | ともに0 | ともに0 |
| `AF_PACKET` のRAW・DGRAM | 拒否 | 拒否 | 拒否 |
| `NETLINK_GENERIC` のRAW | 拒否 | 拒否 | 拒否 |
| `NETLINK_ROUTE` | 作成成功 | 作成成功 | 作成成功 |

拒否はいずれもソケット作成時の `EACCES`。UserService自身のSELinux判定でも、`net_admin`、`net_raw`、パケット用ソケットとGeneric Netlinkの作成が不許可だった。一方、Androidの `MANAGE_WIFI_INTERFACES` や `NETWORK_SETTINGS` は許可され、Wi-Fi DirectやAwareの対応状況を取得できた。

[パケットソケット](https://man7.org/linux/man-pages/man7/packet.7.html)はプロトコル番号0で作成の可否だけを調べた。無線の送信・傍受、チャネル変更、モニターモードへの切替は行っていない。[nl80211による無線機能の照会](https://docs.kernel.org/next/driver-api/80211/cfg80211.html)にも到達できなかった。AndroidのWi-Fi管理権限だけでは、[OWL](https://github.com/seemoo-lab/owl/tree/0ee3263f944ea721c355f826aa90d636d012a512)のようなユーザー空間AWDL実装が必要とする無線アクセスを得られなかった。

## 4. LAN上の試作で得た知見

### 転送手順と安全性

試作では、事前に交換した証明書のSHA-256指紋で相手を固定し、TLS 1.2または1.3で相互認証した。DNS-SDの `_airdrop._tcp.local.` では登録済みの相手だけを照合した。認証方法とサービス名の照合規則は試験用に設計した。

1. `/Discover` で相手の応答を確認し、`/Ask` でファイル名・相対パス・サイズ等をbinary plistで提示した。受信者の承認後、同じTLS接続で `/Upload` を受けた。別の接続から承認を再利用できないようにした。
2. 主にDVZipとnewc cpioを組み合わせ、gzipとodc cpioも検証した。制御メッセージ、圧縮データ、展開後のサイズに別々の上限を設けた。申請とアーカイブを一対一で照合し、絶対パス、親ディレクトリ参照、リンク、特殊ファイルを拒否した。
3. 受信内容を一時保存し、検証と全ファイルの公開が完了してから成功を返した。公開直後に応答が失われた場合、送信側では保存の成否を判別できない。再送時の重複対策が必要になる。
4. 試験では保存後のデータを読み直し、元の合成データとSHA-256・CRC32を照合した。通常のcpioには送信者が署名したSHA-256一覧は含まれない。newcの `070702` が使うバイト和、gzipのCRC、PNGコンテナの目録検証も区別する必要がある。

### 実機とWindowsの測定値

Phone (4a) は5 GHz Wi-Fi、Windows PCは有線で同じLANに接続した。通常ファイルは64 KiBの合成パターンを繰り返した1 GiB。最終試作版のTLS 1.3による各方向1回の記録で、準備・転送・保存や照合を含む。純正AirDropの速度や一般的なファイルでの平均速度は示していない。

| 方向 | 経路 | 全体時間 | 実効速度 | Windows側で測定した区間 |
|---|---|---:|---:|---|
| Android → PC | IPv4 | 40.19秒 | 25.48 MiB/s | 読み取りと照合 35.81秒 |
| PC → Android | IPv4 | 45.91秒 | 22.30 MiB/s | 本文送出 41.84秒、応答待ち 2.38秒 |
| Android → PC | リンクローカルIPv6 | 37.88秒 | 27.03 MiB/s | 読み取りと照合 34.09秒 |
| PC → Android | リンクローカルIPv6 | 46.14秒 | 22.19 MiB/s | 本文送出 42.81秒、応答待ち 1.83秒 |

応答待ちには相手側の処理とネットワーク遅延が含まれ、保存時間だけを分離していない。別の試作版ではIPv4で2 GiBを双方向に転送し、Androidの送信は76.77秒、受信は92.12秒だった。[OpenINMU](OpenINMU.md)への移行前のPNG格納形式で、1 GiBの往復もIPv4・IPv6で確認した。

**未解決の切断**　最終測定より前のIPv6受信試験で、1 GiBの4試行中1回、接続がリセットされた。未公開ファイルを再起動時に回収し、再試行3回は成功した。切断の原因は特定できていない。

### 試験で見つかった設計上の注意点

- **探索**　複数のIP候補を順に待つと、先頭候補のタイムアウトが表示を遅らせた。[RFC 8305](https://www.rfc-editor.org/rfc/rfc8305#section-5)を参考に、応答がない場合は250ミリ秒後に次の候補へ接続した。探索開始から約1 MiBの送信完了までのIPv6試験は、各3回の中央値で12.70秒から0.94秒になった。承認申請と本文送信は選んだ1経路に限定した。
- **送信中の拒否**　受信側が形式非対応や空き容量不足を早期に返す場合、書き込みだけを続けると拒否を見落とす。応答を並行して読み、送信者によるキャンセルと相手による拒否を区別する必要があった。
- **複数ファイルと復旧**　空ファイル、日本語名、最大256件の一括送受信を確認した。IPv4とIPv6で承認枠を共有すると、同時申請の二重承認を防げた。受信途中と一括公開直前の強制終了は、両経路の計4条件で再起動後の回収と再送に成功した。
- **結果の数え方**　USB中継・IPv4・IPv6で各33件、LAN上の画面操作を含む試験でIPv4・IPv6各41件を実行した。最後の2回は各181件が期待どおりだった。異常入力の拒否や中断も含むため、181回の転送成功を意味しない。

## 5. 再検討の条件

1. OS更新や新機種で、正規に利用できる無線リンク、拡張サービス、呼び出し権限を再確認する。端末が純正Quick Share経由で対応していても、第三者アプリから同じ機能を使えるとは限らない。
2. Apple端末を用意し、共有LANの有無、OSバージョン、受信モード、IPv6のインターフェースを記録する。サービスの発見、相手の認証、承認、転送、保存後の照合を個別に判定する。
3. 正規の認証経路を確保したうえで、空・複数・日本語名・大容量の双方向転送、拒否、中断後の復旧を検証する。試験用の事前登録を純正の認証に流用しない。

## 参考にした公開実装とライセンス

| 参照先 | ライセンス | 参照範囲 |
|---|---|---|
| [AirDrop-for-Everything](https://github.com/BenItBuhner/AirDrop-for-Everything/tree/915f627f52d77ba94ee96637393d22b99be9a123) | MIT | 申請形式、転送ID、cpio、DVZipとWindows上の比較 |
| [Windfall](https://github.com/UvejsGj/Windfall/blob/f11bacda9f814d9203299dfb21814b3295e5f4df/docs/protocol-notes.md) | MIT | DVZipのブロック長、アーカイブ先頭のディレクトリ、形式の比較 |
| [WarpShare](https://github.com/moseoridev/WarpShare/tree/9483298d0d58e2d7878af70a159d3ab886b7249c) | Apache-2.0 | Androidの探索方式、gzipとodcの比較 |
| [OpenDrop](https://github.com/seemoo-lab/opendrop/tree/11fe7ba7861093b302bc0637e8cb10adf2d29337)・[Samara](https://github.com/TurcanS/samara/blob/41b37dd948ceb17b23f776d2dace818f0165418f/docs/PROTOCOL.md) | GPLv3 | HTTPの手順・応答、メタデータとアーカイブの観測結果 |
| [OWL](https://github.com/seemoo-lab/owl/tree/0ee3263f944ea721c355f826aa90d636d012a512)・[AWDLの研究](https://www.usenix.org/conference/usenixsecurity19/presentation/stute) | OWLはGPLv3 | 無線機の動作モードと同期の要件 |
| [Shizuku API](https://github.com/RikkaApps/Shizuku-API/tree/5ab1d6f844ca6d24fff691bdaa3bc44c308ce1ca) | MIT | 実行UIDの確認、検査専用アプリのUserService |
| [Tarish](https://tarish.dev/) | サイトにApache-2.0と表記 | 特権サービスとベンダー無線層の構成説明。案内先のソースとライセンスは取得確認できず、コードは不使用 |

比較に使った外部実装や検査用ライブラリはYajuDropに同梱していない。
