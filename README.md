# KScope Mobile (初版)

本アプリはhttps://github.com/dobrishinov/uvk1-kscopeを参考に作られています。
UV-K1(F4HWN v7、KScope-PC.app 起動中) の スペクトラム/ウォーターフォールを表示する Android ネイティブアプリ。
通信仕様は uvk1-kscope の docs/PROTOCOL.md に従う。USB-C OTG で本体のUSB-Cポートに直接接続する。

## ビルド (Linux)
    gradle wrapper --gradle-version 8.7   # 初回のみ
    ./gradlew assembleDebug               # app/build/outputs/apk/debug/

## 使い方
1. 本体で KScope-PC を起動(F → 7)。 2. アプリで「接続」→ USB権限を許可。 3. 範囲(MHz) → Start。
4. 画面タップ = その周波数を受信(スケルチ閉、音は本体スピーカー)。「再開」でスイープに戻る。

## 未実装 / 要確認
- 音声(AUDIOフレーム)、チャンネルスキャン、RX設定(モード/フィルタ/ゲイン)
- 本体VFOへのQSY反映: プロトコルにVFO設定コマンドは無い。UV Studioのキー操作模擬が必要
- 未ビルド・実機未検証(DTR/RTSの要否、CDC認識)

## 追加機能メモ
- 自動受信(しきい値/追従/戻り時間)、スマホ音声、受信モード・帯域・ゲイン、WAV録音(音楽/KScope)
- メモリーchスキャン: 範囲メニューの「メモリーch」→ 全チャンネルかスキャンリストを選ぶ。チャンネルは棒グラフ(名前が軸ラベル)、タップで受信
- 診断値(受信中の左下): f=音声フレーム数 u=再生の切れ目 d=破棄 L=本体側で欠けたサンプル O=リング溢れ R=ADCの端に当たった数
- 未ビルド・実機未検証の部分があるため、ビルドエラーが出たらログを確認
- 受信ログ(本体のRF Log): 範囲メニューの「受信ログ」。本体でKScopeをEXITしてから使う(本体のK5Viewer方式で通信)。一覧は新しい順、CSVはダウンロード/KScopeに保存。参考: UV-Remote
- 放送FM(76-108MHz): タップするとメインの受信機ではなく本体のFMチップ(広帯域FM)で受信。この帯域では自動受信(しきい値停止)は使えない
- 設定は次回起動時に復元: 範囲、自動受信/しきい値/戻り時間/追従、スマホ音声/音量、受信モード・帯域・ゲイン、設定パネルの開閉(録音とプリセット選択は保存しない)

License
Apache License 2.0, see LICENSE and NOTICE. The app API and the packing tools in app/sdk/ are the F4HWN firmware's. The page's font is Selawik (Microsoft, SIL Open Font License 1.1, web/fonts/OFL.txt), carried by the page so that it looks the same on every system.
