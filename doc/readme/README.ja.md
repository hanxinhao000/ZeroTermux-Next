[English](../../README.md) · [简体中文](README.zh.md) · [Français](README.fr.md) · [Bahasa Indonesia](README.id.md) · 日本語 · [한국어](README.ko.md)

<p align="center">
  <img src="../icon/zerotermux-next-icon.svg" width="72" alt="ZeroTermux-Next">
</p>

<h1 align="center">ZeroTermux-Next</h1>

<p align="center">
  <strong>ゼロから始める新しいターミナル体験</strong><br>
  ZeroTermux を再設計した Android 向け Linux 環境管理アプリ。
</p>

<p align="center">
  Android 8.0+ · arm64-v8a · GPL-3.0
</p>

## 主な機能

- **ディストリビューションと Termux 互換環境**：Linux ディストリビューションのダウンロードと、公式リポジトリを使う Termux 互換環境に対応しています。
- **複数の実行エンジン**：同じ rootfs を PRoot、chroot-ng、ruri chroot の間で切り替えられ、再利用可能なランタイムプロファイルも管理できます。
- **ローカル環境と SSH の一元管理**：ホーム画面でローカル環境と SSH ホストをまとめて管理し、複数セッション、IME 変換入力、物理キーボード、自動再接続に対応しています。
- **バックアップと暗号化同期**：環境ごとのインポート・エクスポートやシステムファイルピッカーからのホーム参照に対応し、設定と AES-GCM 暗号化済み SSH 秘密鍵を WebDAV、Cloudflare Workers、SFTP で同期できます。
- **プラグインと AI アシスタント**：配色、拡張キー、パネル、ターミナル操作、ホームとランチャーの入口、バックグラウンドタスクをプラグインで拡張できます。依存プラグインは自動でインストールされ、プラグインの認証情報は端末内で暗号化して保存されます。ターミナル AI アシスタントは OpenAI 互換または Anthropic 互換の API で複数回のやり取りができます。
- **リモートアクセスと MCP**：同じローカルネットワーク上のペアリング済みブラウザから環境、セッション、設定を管理でき、ほかの AI クライアントを MCP で接続できます。権限テンプレートでそれぞれに許可する操作を限定し、コマンドはスマートフォンでの確認を待ってから実行されます。
- **多言語対応**：簡体字中国語、英語、フランス語、インドネシア語、日本語、韓国語を内蔵しています。

## インストールと要件

現在開発中であり、正式版はまだ公開されていません。

- **Android**：8.0（API 26）以上
- **対応アーキテクチャ**：`arm64-v8a`
- **PRoot（既定）**：root 不要、最も高い互換性
- **chroot-ng（実験的）**：root 不要、`arm64-v8a` のみ、システム側の対応が必要。ファイル操作は PRoot より 2〜5 倍速い（[測定結果](../runtime.en.md#performance-of-chroot-ng-and-proot)）
- **chroot（ruri）**：root が必要、選択または起動時のみ権限を要求

## 旧 ZeroTermux からの移行

- 旧 ZeroTermux の `.tar.gz`、`.tar.bz2`、`.tar.xz` バックアップと一般的な rootfs アーカイブをインポートできます。
- 旧バックアップ内にディストリビューションが含まれる場合、既定で独立した環境として取り込み、Termux 環境は必要に応じて追加できます。
- エクスポートした Termux 環境は旧来の構造を保ち、旧 ZeroTermux でも復元できます。

## ソースからのビルド

JDK 17、Python 3、make、Android SDK（CMake および固定バージョンの NDK を含む）が必要です。詳細は [開発ガイド](../development.en.md) を参照してください。

```bash
python3 tools/upstream.py prepare
./gradlew :app:assembleDebug
```

## ドキュメント

- [設計ドキュメント](../design.en.md)：製品方針、画面ルール、文言規約
- [アーキテクチャ](../ARCHITECTURE.en.md)：ディレクトリ構成、階層、制約
- [ランタイムコア](../runtime.en.md)：実行エンジン、バックアップ形式、同期、カタログ
- [プラグイン開発](../plugins.en.md)：パッケージ構成、拡張ポイント、スクリプト規約
- [開発ガイド](../development.en.md)：ローカルビルド、デバッグ機能、検証手順
- [アップストリーム](../upstreams.en.md)：依存元の情報、バージョン、ライセンス

## 貢献方法

- **不具合報告とコード**：[CONTRIBUTING.en.md](../../CONTRIBUTING.en.md) を参照してください。拡張ポイントで実現できる機能はプラグインとして作成します。
- **翻訳**：コードの記述は不要です。`translations/` 内の CSV を編集してください（手順は [Translations](../../CONTRIBUTING.en.md#translations)）。
- **AI ツールの利用**：作業前に [AGENTS.md](../../AGENTS.md) を AI ツールに読ませてください。

## ライセンスと謝辞

本プロジェクトは [GPL-3.0](../../LICENSE) で公開されています。

Termux、ZeroTermux、PRoot、chroot-ng、ruri などのオープンソースプロジェクトを基盤としています。詳細は [アップストリーム](../upstreams.en.md) および [素材の出典](../development.en.md#material-sources) を参照してください。
