# Changelog

## [Unreleased] — source updates after v2.3.0

> **Release status:** The published v2.3.0 APK does not contain these changes.
> A debug test APK, if available from GitHub Actions, is not a new release.
> It may have a different signing key; uninstalling the old app deletes its
> private workspace. Back up data before changing installations.

### Implemented
- Interface localization: **Simplified Chinese** (简体中文) joins English and
  Indonesian in Settings → Language. Chinese follows the system locale on
  first launch and applies immediately without restarting the app.
- AFFT Manager opens the internal filesystem workspace and edits supported
  UTF-8 text files (up to 1 MiB) with conflict checks and atomic replacement.
  The editor supports text search and displays whether changes are unsaved.
- Experimental replacement of existing regular filesystem workspace files
  through the document picker, with a private per-file backup before
  replacement or text save and recovery of the latest contents. Deletions,
  moves and renames are not backed up; full metadata preservation and
  on-device behavior remain unverified.
- File properties show available workspace attributes without treating them
  as verified firmware metadata.
- Repeated filesystem and payload extractions use separate output folders.
  Symlink-safe deletion and storage-capability checks protect earlier data.
- Filesystem exports are copies and reject incomplete metadata or unsupported
  destination capabilities; EROFS workspace export is blocked when its
  `fs_config` metadata is unavailable.
- EROFS extraction attempts to separate the filesystem root from the
  extractor's configuration sidecars. Metadata completeness and repack use
  are not verified; the extracted workspace remains diagnostic.
- Filesystem repack creates uniquely named diagnostic images, warns about
  missing or mismatched metadata, and retains the workspace output if export
  fails.
- Round-trip manifests record source format, UID/GID/mode capture status and
  counts observed in the extracted tree, not proof of original metadata
  preservation. Repack requires the matching internal workspace and manifest,
  checks the output superblock before export, and writes a diagnostic report.
  EXT4 repack requires a matching `fs_config` and resets root metadata.
  F2FS repack is not supported.
- Experimental ZIP bundle export/import for a selected filesystem workspace
  stores symlink records separately and imports into a new workspace without
  replacing the existing one. Regular files may be edited, added, deleted or
  renamed externally. Hard links and renaming/deleting symlink parents are
  unsupported; metadata for changed paths must be reviewed manually.
- Boot and filesystem screens offer read-only AVB header/footer inspection
  for raw images. It reports unverified header fields only; it does not
  authenticate the image, check device trust or sign.
- Super repack displays a diagnostic warning and writes a report. It does not
  restore the source layout; optional `lpdump` output is not applied and
  `lpdump` is not bundled.
- An opt-in tool makes a separate standalone top-level vbmeta copy with AVB
  verification and hashtree flags disabled. The original is retained; no
  image is flashed. Signed input is checked against its embedded key only.
- Native tool source builds, license notices, error reporting, and filesystem
  and payload extraction checks were updated.

### Not yet complete / warnings
- AFFT Manager follow-up remains unfinished: backups and recovery for deleted,
  moved or renamed files and folders; a workspace change inventory; richer
  metadata/symlink management and pre-repack checks; and support for other
  firmware workspaces. Older workspaces must be shown as having an unknown
  baseline until the user explicitly sets the current state as a baseline.
  A binary/hex editor is not implemented.
- **Do not flash diagnostic filesystem or vbmeta images.** Complete SELinux,
  xattr, capabilities and hardlink preservation and verification are not
  available. Matching the recorded filesystem format does not establish
  flash compatibility.
- Do not flash super or boot-family repacks without independent,
  device-specific validation. The app cannot verify the super layout, boot
  compatibility, AVB trust chain, or rollback requirements. DTBO-specific
  editing and repacking are not established by the current boot workflow.
- Bundle sidecars are not authenticated; successful import does not prove
  preservation of filesystem metadata or flash compatibility. Hard-link
  workspaces are rejected. The earlier unsafe ZIP importer remains disabled.
- The vbmeta copy is not re-signed and modifying flags can invalidate its
  signature. The app does not verify a trusted device key, AVB chain,
  rollback, device compatibility or bootloader state. An unlocked bootloader
  does not guarantee success. Disabling AVB weakens security and can lead to
  boot failure or data loss.
- Workspace editing, native tools and these firmware workflows still require
  validation on actual Android devices. Back up data and keep a recovery path.
- The current source changes have not been built or tested on Android; local
  Gradle testing was blocked by the unavailable Android Gradle plugin/SDK.
- In v2.3.0, deleting a folder containing a symbolic link may affect files at
  the target. This does not mean that all files are automatically deleted.

## [2.3.0] — 2026-08-14

### Added
- **Navigasi baru (Tools Hub)** — sealed-class routes, back stack Android, deep link antar-tool (`afft://home`, `afft://files`, `afft://tools/{toolId}`)
- **UI profesional** — header konsisten (ScreenHeader), alur bernomor (01/02/03), dialog seragam (AppDialog) di semua layar tool & File Manager
- **Repack dari folder bebas** — folder sumber repack bisa dipilih dari mana saja via browser folder bawaan atau pemilih folder sistem (SAF); daftar partisi & `file_contexts` ikut di-refresh dari folder kustom
- **Riwayat operasi persisten** — history tersimpan per proyek (`history.json`); extract/repack payload/super/filesystem/boot kini tercatat di riwayat proyek; user bisa menghapus riwayat dari sheet Operation History
- **Resume point** — `lastTool`/`lastFile`/`lastStep` tersimpan di metadata; Home menampilkan **Proyek Terbaru** untuk melanjutkan proyek dari tempat terakhir
- **Resume banner (deteksi otomatis)** — Home otomatis mendeteksi proyek dengan titik lanjut dan menampilkan banner **Lanjutkan** untuk membuka tool terakhir
- **Klaim fitur diselaraskan** — Payload = analyze & unpack (repack `payload.bin` tidak didukung), daftar 7 tipe boot dilengkapi di UI
- **Komponen UI reusable** — `AppDialog`, `DialogOptionCard`, `CheckableOptionRow`, `RepackSourceCard`, `SafTree`

### Changed
- **Service split** — ekstrak `LogManager` & `StorageManager` dari `AFFTService`
- Semua dialog (hapus, salin, pindah, buat folder, rename, properti, partisi, browser file) memakai desain seragam

### Testing
- 135 unit test hijau (parsers, engine, workspace, coordinator, AFFTService, sparse, shell)

## [2.2.0] — 2026-08-08

### Added
- **Workspace Engine** — operasi firmware berbasis proyek (create/open/close/rename/delete, recent projects, metadata, history, events, thread-safe persistence)
- **Firmware Analysis Engine** — framework parser tunggal (FirmwareParser) dengan health score, validation & rekomendasi
- **Parser Payload / Boot / Super / Filesystem** — analisis metadata-only (aman untuk image 8–10+ GB) + FirmwareInspector & dashboard (StatusPanel, WorkspaceCard, QuickMetrics)
- **SHA-256 payload on-demand** — metadata tampil instan; hash dihitung lazy/opsional (analisis 8 GB: 9,3 s → 105 ms)
- **Backup policy** — data kerja, workspace & binary dikecualikan dari Android backup (cloud & device transfer)
- Toggle **pencatatan log** (log recording) di sidebar
- CI menjalankan **unit test** otomatis (121 test) di GitHub Actions
- **UI premium**: ikon single-tone + tint dari tema, font custom (Inter & JetBrains Mono, OFL-1.1)
- **Preset tema**: 6 preset (AFFT Green, Midnight Cyan, Amber Solar, Violet Nebula, Cherry Red, Dark Gray Premium) + mode System/Dark/Light + dynamic color, tersimpan permanen
- **Pengaturan Bahasa**: default English, bisa switch ke Bahasa Indonesia; dialog About & semua dialog info mengikuti bahasa global
- **Metadata interaktif**: nilai panjang/krusial dibuka bottom sheet (copy/share / open folder)
- **Dialog About**: Developer, Fitur, Kredit Pihak Ketiga, Lisensi & Atribusi jadi halaman terpisah; dokumen lisensi dibundel di dalam APK (Apache-2.0, OFL-1.1, third-party notice)

### Changed
- **Bump version 2.1.1 → 2.2.0**
- **License MIT → Apache-2.0**
- Rebrand ke **AFFT Toolkit** (launcher, top bar, sidebar drawer, About, monitor)
- File Manager dirombak menjadi **AFFT Manager** (create folder, rename, properties, quick-location chips, layout lebih ringkas)
- About dialog didesain ulang (logo, tagline, halaman terpisah: Pengembang / Fitur / Kredit / Lisensi, bahasa global, kredit liblzma/libzstd)
- Batas manifest payload diturunkan 256 MB → 16 MB (cegah alokasi memori berlebih dari header nakal/corrupt)
- Klasifikasi error lebih jelas: status **INVALID_HEADER** (magic/header salah); file terpotong → **CORRUPTED_METADATA** (sebelumnya jatuh ke "Parser Failure" generik)

### Fixed
- Sinkronisasi state debug mode setelah aktivitas dibuat ulang
- Pipeline log dibuat thread-safe (logLock), duplikasi log dihilangkan
- Sparse image rusak/non-sparse ditolak dengan validasi terstruktur (tanpa crash)
- Operasi panjang (copy/extract/convert) respect coroutine cancellation — proses di-destroy, output parsial dibersihkan
- WorkspaceEngine thread-safe (synchronized lock) — history/metadata tidak korup saat operasi paralel

### Testing
- 121 unit test hijau (parsers, engine, workspace, coordinator, AFFTService, sparse, shell)
- Regression & performance verification: seluruh analisis metadata ms-level; stress 30× open/analyze/close stabil

## [2.1.1] — 2026-07-05

### Fixed
- **11GB copy crash**: Replaced blocking `File.copyTo()` with chunked streaming on IO dispatcher
- **Repack optimization**: Skip simg2img for RAW partitions (lpunpack output is already raw)
- **Removed -S flag from lpmake**: Direct raw output, safe for flashing

### Changed
- Replaced lucky-arch with **lpunpack/lpmake/simg2img** static AOSP binaries
- Bump version 2.1.0 → 2.1.1

## [2.1.0] — 2026-07-04

- Super unpack/repack with lucky-arch
- Boot repack (historical release note; current source does not provide AVB signing)
- File Manager upgrade (search, sort, rename, properties)
- Full-screen About dialog with binary credits
- Fixed ANR, duplicate logs, boot auto-detect

## [2.0.3] — 2026-06-28

- **Critical fix**: Rebuilt payload-dumper-go as static binary (CGO_ENABLED=0)
- Logs Viewer + auto-cleanup
- ShellExecutor fallback chain (direct → linker64 → sh -c)

## [2.0.2] — 2026-06-27

- Sidebar drawer console log
- Safety check for clean (canonicalPath)
- Export via renameTo (instant) + fallback copy

## [2.0.1] — 2026-06-26

- Auto-detect input files
- EROFS support
- ELF dynamic/static detection

## [2.0.0] — 2026-06-25

- Initial release
