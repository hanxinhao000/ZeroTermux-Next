[English](../../README.md) · [简体中文](README.zh.md) · [Français](README.fr.md) · Bahasa Indonesia · [日本語](README.ja.md) · [한국어](README.ko.md)

<p align="center">
  <img src="../icon/zerotermux-next-icon.svg" width="72" alt="ZeroTermux-Next">
</p>

<h1 align="center">ZeroTermux-Next</h1>

<p align="center">
  <strong>Pengalaman terminal baru, dibangun dari nol.</strong><br>
  Pengelola lingkungan Linux untuk Android, dirancang ulang dari ZeroTermux.
</p>

<p align="center">
  Android 8.0+ · arm64-v8a · GPL-3.0
</p>

## Fitur

- **Distribusi dan Termux kompatibel**: Unduh distribusi Linux atau aktifkan Termux kompatibel menggunakan repositori resmi.
- **Beberapa mesin runtime**: Pindahkan rootfs distribusi antara PRoot, chroot-ng, dan ruri chroot dengan profil runtime yang dapat digunakan ulang.
- **Lokal dan SSH di satu tempat**: Kelola lingkungan lokal dan host SSH bersama, lengkap dengan banyak sesi, komposisi IME, dukungan keyboard fisik, dan sambung ulang otomatis.
- **Cadangan dan sinkronisasi terenkripsi**: Ekspor dan impor lingkungan secara terpisah, akses direktori home melalui pemilih berkas sistem, serta sinkronkan pengaturan dan kunci SSH terenkripsi AES-GCM lewat WebDAV, Cloudflare Workers, atau SFTP.
- **Plugin dan asisten AI**: Perluas skema warna, tombol tambahan, panel, aksi terminal, entri di beranda dan peluncur, serta tugas latar belakang melalui plugin; dependensi terpasang otomatis dan kredensial plugin dienkripsi di perangkat. Asisten AI terminal mendukung percakapan berkelanjutan melalui API yang kompatibel dengan OpenAI atau Anthropic.
- **Akses jarak jauh dan MCP**: Kelola lingkungan, sesi, dan pengaturan dari peramban yang dipasangkan di jaringan lokal yang sama, dan izinkan klien AI lain terhubung melalui MCP. Templat izin membatasi apa yang boleh dilakukan masing-masing, dan perintah menunggu konfirmasi di ponsel.
- **Antarmuka multibahasa**: Mandarin Sederhana, Inggris, Prancis, Indonesia, Jepang, dan Korea.

## Instalasi dan persyaratan

Sedang dalam pengembangan, belum ada rilis resmi.

- **Android**: 8.0 (API 26) atau lebih baru
- **Arsitektur**: `arm64-v8a`
- **PRoot (bawaan)**: Tanpa root, kompatibilitas terluas
- **chroot-ng (eksperimental)**: Tanpa root, khusus `arm64-v8a`, memerlukan dukungan sistem; operasi berkas 2 sampai 5 kali lebih cepat daripada PRoot ([hasil pengukuran](../runtime.en.md#performance-of-chroot-ng-and-proot))
- **chroot (ruri)**: Memerlukan root, hanya diminta saat dipilih atau dijalankan

## Migrasi dari ZeroTermux

- Impor cadangan asli `.tar.gz`, `.tar.bz2`, `.tar.xz`, serta arsip rootfs standar.
- Distribusi yang tertanam di dalam cadangan asli dipisahkan menjadi lingkungan mandiri secara bawaan, sedangkan lingkungan Termux bersifat opsional.
- Lingkungan Termux yang diekspor mempertahankan struktur asli sehingga tetap dapat dipulihkan di ZeroTermux lama.

## Membangun dari kode sumber

Memerlukan JDK 17, Python 3, make, dan Android SDK (termasuk CMake serta versi NDK yang ditetapkan). Lihat [panduan pengembangan](../development.en.md).

```bash
python3 tools/upstream.py prepare
./gradlew :app:assembleDebug
```

## Dokumentasi

- [Desain](../design.en.md): Posisi produk, aturan antarmuka, dan penulisan teks
- [Arsitektur](../ARCHITECTURE.en.md): Struktur direktori, lapisan, dan batasan
- [Runtime](../runtime.en.md): Mesin runtime, format cadangan, sinkronisasi, dan katalog
- [Plugin](../plugins.en.md): Struktur paket, titik ekstensi, dan protokol skrip
- [Pengembangan](../development.en.md): Build lokal, alat debug, dan verifikasi
- [Upstream](../upstreams.en.md): Sumber hulu, versi, dan lisensi

## Berkontribusi

- **Laporan masalah dan kode**: Lihat [CONTRIBUTING.en.md](../../CONTRIBUTING.en.md). Fitur yang dapat dibuat melalui titik ekstensi sebaiknya ditulis sebagai plugin.
- **Terjemahan**: Tidak perlu menulis kode. Sunting tabel CSV di `translations/`; lihat [Translations](../../CONTRIBUTING.en.md#translations).
- **Alat AI**: Pastikan alat AI membaca [AGENTS.md](../../AGENTS.md) terlebih dahulu.

## Lisensi dan ucapan terima kasih

Berlisensi [GPL-3.0](../../LICENSE).

Dibangun di atas Termux, ZeroTermux, PRoot, chroot-ng, ruri, dan proyek sumber terbuka lainnya. Lihat [Upstream](../upstreams.en.md) dan [Sumber materi](../development.en.md#material-sources).
