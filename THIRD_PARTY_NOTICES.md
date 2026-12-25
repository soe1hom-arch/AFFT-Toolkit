# Third-Party Notices

## Apache Commons libraries

The app uses Apache Commons Compress 1.28.0 and its runtime dependencies
Apache Commons IO 2.20.0, Apache Commons Lang 3.18.0, and Apache Commons Codec
1.19.0, all under the Apache License 2.0. These products include software
developed at The Apache Software Foundation (https://www.apache.org/).
Copyright 2002-2025 (Compress, IO, Codec) and 2001-2025 (Lang) The Apache
Software Foundation. See `app/src/main/assets/legal/APACHE-2.0.txt`.

AFFT-Toolkit (AFFT) bundles third-party binaries to
run unpack/repack operations directly on Android devices. Each binary
below is the work of its respective owner and is subject to its upstream
license. The Apache-2.0 license on this project **does not** cover these binaries.

All binaries are stored in `app/src/main/jniLibs/arm64-v8a/` (as
`lib<name>.so`) and one fallback in `app/src/main/assets/bin/`.

| Binary | Source | License |
|--------|--------|---------|
| `payload-dumper-go` | [ssut/payload-dumper-go](https://github.com/ssut/payload-dumper-go/tree/a51234eaead276ff3d8b8c4c439c51c7f46a96a8) | Apache-2.0 upstream; legacy binary not proven built from clean source, CI rebuild |
| `lpmake` / `lpunpack` | [AOSP system/core (liblp)](https://android.googlesource.com/platform/system/core/) | Apache-2.0 |
| `simg2img` | [AOSP system/core (libsparse)](https://android.googlesource.com/platform/system/core/) | Apache-2.0 |
| `magiskboot` | [Magisk v30.7](https://github.com/topjohnwu/Magisk/tree/e8a58776f1d7bdf852072ad0baa6eceb9a1e4aac) | GPL-3.0-or-later |
| `make_ext4fs` | Binary identical to [rendiix/make_ext4fs](https://github.com/rendiix/make_ext4fs/tree/4b805b4ff0129fb8df553247c1edce2fecfada6e) | Apache-2.0 on the project; dependencies have their own licenses |
| `debugfs` | [e2fsprogs v1.47.0](https://github.com/tytso/e2fsprogs/tree/25ad8a431331b4d1d444a70b6079456cc612ac40) | GPL-2.0; LGPL-2.0, BSD-style, and MIT-style for related libraries |
| `mkfs.erofs` / `extract.erofs` | [sekaiacg/erofs-tools](https://github.com/sekaiacg/erofs-tools/tree/4f5d6efc225cf90064a8196b1412692fb89e1e69); CI rebuilds | GPL-2.0-or-later and related component licenses; see notes below |
| `liblzma` / `libzstd` (via cgo) | [XZ 5.4.6](https://github.com/tukaani-project/xz/tree/v5.4.6) / [zstd 1.5.5](https://github.com/facebook/zstd/tree/v1.5.5) | Public domain / BSD-3-Clause; legacy binary not proven to match these versions |

Notes:

- Some components have build scripts in `tools/`; these scripts have not
  proven the origin of all bundled binaries. Please read the upstream licenses
  before redistributing.
- If you distribute an APK containing GPL binaries (e.g. GPL-3.0),
  make sure to fulfill GPL license obligations, including providing corresponding
  source code.
- The CI workflow builds `debugfs` from e2fsprogs v1.47.0 with
  `tools/build_licensed_binaries.sh`. The build on the validation branch has
  succeeded, but binary functionality on an Android device has not been tested. The legacy
  binary in the repository is not proven to come from that source.
- The build script applies `tools/debugfs-fs-config.patch` to `rdump` to
  save UID/GID/mode to a sidecar and avoid `chown` when the sidecar is active.
  App extraction uses internal storage so symlinks can be created.
  The sidecar does not store SELinux labels or capabilities; the result must not
  yet be considered flash-ready without additional validation on a device.

## EROFS Tools

The legacy `libmkfs.erofs.so` and `libextract.erofs.so` binaries stored in the
repository are identical to
`mkfs.erofs` and `extract.erofs` in the
[Android arm64 v1.8.10-251217 release](https://github.com/sekaiacg/erofs-tools/releases/tag/v1.8.10-251217).
Their respective SHA-256 hashes:

- `mkfs.erofs`: `e724b80d259d6c2947b9374a668eb5a09e5a8e4400ba6708aa5605a52e6adfb8`
- `extract.erofs`: `13fa27c5626766607e8ce5c58b1ba1710709cea732d8d380a57449db39b2eae0`

The release tag points to commit `7274417816e3adfe0cd6d4a8ff194ec5f41268f4`,
but the [upstream release workflow](https://github.com/sekaiacg/erofs-tools/actions/runs/20300795535)
that ran when the assets were published used commit
[`4f5d6efc225cf90064a8196b1412692fb89e1e69`](https://github.com/sekaiacg/erofs-tools/tree/4f5d6efc225cf90064a8196b1412692fb89e1e69);
the two commits differ. To obtain the source that served as input to that
workflow, checkout this latter commit and run
`git submodule update --init --recursive`. Build scripts, patches (including
the `libselinux` patch), and submodule revisions are in the source. According to
[upstream COPYING](https://github.com/sekaiacg/erofs-tools/blob/4f5d6efc225cf90064a8196b1412692fb89e1e69/COPYING),
some library files are available under a choice of GPL-2.0-or-later or Apache-2.0,
while other files are generally GPL-2.0-or-later unless stated otherwise. The
GPL-2.0 text is included at `assets/legal/GPL-2.0.txt`. Dependencies and build outputs
have not been completely verified; matching release binaries does not prove an
identical rebuild. Upstream build logs have expired so build details and cache
cannot be confirmed from the logs.

The CI workflow now builds both executables from that commit and
pinned submodules using
[`tools/build_erofs.sh`](https://github.com/soe1hom-arch/AFFT-Toolkit/blob/56e7cfffa14693fb8e996e2747ecf10b13160d46/tools/build_erofs.sh).
Build changes are provided as
[`tools/erofs-no-fuse.patch`](https://github.com/soe1hom-arch/AFFT-Toolkit/blob/56e7cfffa14693fb8e996e2747ecf10b13160d46/tools/erofs-no-fuse.patch);
the upstream source also contains a `libselinux` patch applied during build.
The AFFT patch removes libfuse from linking both executables, and the script
checks the link commands. The build and a simple round-trip test with ARM64
QEMU succeeded; this is not testing on an Android device. Direct Gradle builds
without that script still use the legacy binaries in the repository.

Revisions of all submodules listed at the build commit were found in public
repositories; for AOSP submodules, commits were also found on the GitHub mirror. The file
`assets/legal/EROFS-DEPENDENCIES.txt` includes licenses and notices from the
build input revisions, including lz4, XZ, zstd, zlib, PCRE2, libselinux, libc++,
xxHash, AOSP components, and e2fsprogs UUID headers.

The upstream configuration for the legacy binaries listed **libfuse as a static library**.
The `lib` and `include` directories of libfuse are available under LGPL-2.1; the LGPL-2.1
text is included at `assets/legal/LGPL-2.1.txt`. A static search of the `mkfs`,
`extract`, `lib`, and `include` sources at the build commit found no
calls to `fuse_*` functions or includes of FUSE headers. This is not proof of the contents
of stripped binaries or all actual build inputs.
If present, fulfillment of LGPL obligations for library replacement/relinking must
be ensured; source alone and this notice are not proof that those obligations have been met.
Distribution obligations for the legacy binaries still need to be verified; do not assume
compliance is complete.

The legacy EROFS binaries and CI builds target Android API 31, per upstream;
compatibility with Android API 26–30 supported by the app has not
been verified.

## make_ext4fs

The `libmake_ext4fs.so` binary is identical to
[`make_ext4fs-arm64-v8a`](https://github.com/rendiix/make_ext4fs/blob/4b805b4ff0129fb8df553247c1edce2fecfada6e/prebuilt_binary/make_ext4fs-arm64-v8a)
published in the `rendiix/make_ext4fs` repository. SHA-256:
`479404776297664fe176782865c732412ceb920cb1e09b7a31a585df38475618`.
That repository contains source and build scripts; its main license is
Apache-2.0, but it also contains other libraries including zlib and libselinux.
Related notices are available at `assets/legal/MAKE-EXT4FS-NOTICES.txt`.
Binary matching has not proven that the source and scripts at that exact commit
were used to build it; rebuilding has not been verified.
This binary has an Android API 30 NDK marker; compatibility on Android
API 26–29 has not been verified.

## debugfs

`libdebugfs.so` currently stored in the repository has SHA-256
`ce04079ba2c99963e069b8cebc358109cf33e558c391af06921a99d7355fa035`
and contains an e2fsprogs 1.47.0 marker. [Upstream NOTICE](https://github.com/tytso/e2fsprogs/blob/25ad8a431331b4d1d444a70b6079456cc612ac40/NOTICE)
states that utilities are licensed under GPL-2.0, `lib/ext2fs` and `lib/e2p` under LGPL-2.0,
`lib/uuid` under BSD-style, and `lib/et` and `lib/ss` under MIT-style. License texts
and related notices are in `assets/legal/`. The legacy binary is not proven to come from
upstream source. The build workflow rebuilds it from commit
`25ad8a431331b4d1d444a70b6079456cc612ac40` before building the APK, but
the resulting binary has not been tested on an Android device; do not distribute
the stored legacy binary relying on that notice alone.

## payload-dumper-go

Binary metadata indicates the upstream module at commit
[`a51234eaead276ff3d8b8c4c439c51c7f46a96a8`](https://github.com/ssut/payload-dumper-go/tree/a51234eaead276ff3d8b8c4c439c51c7f46a96a8)
and `vcs.modified=true`. The upstream license at that commit is
Apache-2.0. The binary records Go 1.22.12, `CGO_ENABLED=1`, liblzma/zstd library
paths, as well as Go module versions in metadata. Native library versions
are not recorded in metadata and cannot be confirmed from old scripts. The binary
cannot be proven to come from clean source at that commit.
`tools/build_payload_dumper.sh` pins the source to that revision and
rebuilds from a clean working tree, with XZ 5.4.6 and zstd 1.5.5
as options for new builds. The new zstd archive is applied to a local copy
of the `gozstd` Go module, without modifying the Go module cache. Local patch
`tools/payload-dumper-errors.patch` propagates worker extraction errors,
prevents output overwrites, and adds status markers for the app.

License notices for Go dependencies are included in
`assets/legal/PAYLOAD-GO-DEPENDENCIES.txt`; XZ and zstd licenses are in
`assets/legal/NATIVE-COMPRESSION-LICENSES.txt`. The stored legacy binary
is not proven reproducible. The workflow is configured to build a new binary
from pinned source before packaging the APK. The build on the validation branch
succeeded, but the resulting binary has not been tested on an Android device.

## MagiskBoot v30.7

The `app/src/main/jniLibs/arm64-v8a/libmagiskboot.so` binary is identical to
`lib/arm64-v8a/libmagiskboot.so` in the
[official Magisk v30.7 APK](https://github.com/topjohnwu/Magisk/releases/tag/v30.7).
Binary SHA-256: `d7440e2cd89899426e809554bf793baef9804ccbe5a52ce34a8b6242725d3c77`.

Magisk v30.7 source: https://github.com/topjohnwu/Magisk/tree/e8a58776f1d7bdf852072ad0baa6eceb9a1e4aac
(commit `e8a58776f1d7bdf852072ad0baa6eceb9a1e4aac`). Clone the repository and
checkout that commit, then run `git submodule update --init --recursive`
to fetch the corresponding submodules. Upstream build instructions are available at
https://github.com/topjohnwu/Magisk/blob/v30.7/docs/build.md and `build.py`
at that commit. Rebuilding has not been verified to produce identical bytes.

Magisk is licensed under GPL-3.0-or-later; the GPL-3.0 text is included in the APK at
`assets/legal/GPL-3.0.txt`. MagiskBoot is provided without warranty.

## Font

The following fonts are bundled in `app/src/main/res/font/` and are subject to the
SIL Open Font License 1.1 (OFL-1.1):

| Font | Source | License |
|------|--------|---------|
| Inter (Regular, Medium, SemiBold, Bold) | [rsms/inter](https://github.com/rsms/inter) | OFL-1.1 |
| JetBrains Mono (Regular, Medium, Bold) | [JetBrains/JetBrainsMono](https://github.com/JetBrains/JetBrainsMono) | OFL-1.1 |

Font license notes: both fonts are licensed under the SIL Open Font License 1.1
(OFL-1.1). The full text of OFL-1.1 is available at
https://openfontlicense.org/ and accompanies the .ttf files according to their
binary type. The fonts are shipped in the APK solely in the context of the application
(for display purposes) and are not sold separately.
